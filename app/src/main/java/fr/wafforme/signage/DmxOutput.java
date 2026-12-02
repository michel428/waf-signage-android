package fr.wafforme.signage;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;


/**
 * Lumières du club, calculées par la box :
 *  - lyres DMX512 par adaptateur USB « Open DMX » (puce FTDI FT232R) ;
 *  - ruban LED Bluetooth (BleStrip), qui suit les mêmes ambiances.
 *
 * L'adaptateur n'a pas de processeur : c'est l'appli qui fabrique la trame
 * DMX en continu (≈ 30 fois / s) : BREAK, puis 1 octet de départ (0) et les
 * 512 canaux, à 250 000 bauds, 8 bits, 2 bits de stop, sans parité.
 * Pilotage direct de la puce FTDI (requêtes de contrôle USB), sans bibliothèque.
 *
 * La page du player envoie l'ambiance voulue (WafApp.dmxSet) : une scène, ou
 * une séquence {"seq":[{program, strip, dur, fade}, …]} jouée en boucle.
 * On passe en fondu d'une ambiance / d'une étape à l'autre.
 */
class DmxOutput {
    private static final int FTDI_VID = 0x0403;
    private static final String ACTION_PERM = "fr.wafforme.signage.USB_PERMISSION";

    // Requêtes FTDI (protocole SIO)
    private static final int REQ_RESET = 0, REQ_FLOW = 2, REQ_BAUD = 3, REQ_DATA = 4;
    private static final int DATA_8N2 = 8 | (2 << 11);       // 8 bits, sans parité, 2 stop
    private static final int BREAK_ON = 1 << 14;

    private final Context ctx;
    private final UsbManager usb;
    private final BleStrip strip;
    private UsbDeviceConnection conn;
    private UsbEndpoint out;
    private int iface = 0;
    private Thread loop;
    private volatile boolean running = false;
    private volatile String status = "aucun adaptateur";
    // Fiabilité (v3.93) : envois ratés comptés, reconnexion automatique
    private int fails = 0, reconnects = 0;
    private long lastTry = 0, lastPerm = 0;
    private final long createdAt = System.currentTimeMillis();

    /** Une étape d'ambiance : lyres + ruban, durée et fondu d'entrée. */
    private static final class Step {
        DmxProgram p; DmxProgram s; boolean sOff; long dur, fade;
        int[][] map;   // « suit les lyres » : canaux r, g, b, w, intensité de chaque lyre (couleur lue sur la sortie DMX réelle)
    }

    private final byte[] frame = new byte[513];              // [0] = code de départ
    private final float[] from = new float[513];             // valeurs au moment du changement
    private final float[] cur  = new float[513];             // dernières valeurs envoyées
    private Step[] steps = {step(null, null, 60000, 0)};
    private long total = 60000, seqStart = 0;
    private int curStep = 0;
    private long fadeStart = 0, fadeMs = 0;
    private final float[] sCur = new float[3];               // couleur actuelle du ruban (lissée)
    private final Object lock = new Object();

    // ── Mode musique (v2.1) : son reçu du PC musique (AudioLink) ──
    private final AudioLink audio = new AudioLink();
    private volatile boolean musicOn = false;                // ambiance du moment : réagit à la musique ?
    private volatile float mDepth = 0.55f, mMove = 1f, mColor = 1f;
    // Style « libre » : la musique choisit elle-même couleurs et mouvements
    private volatile boolean mFree = false;
    private volatile int[][] mFx = new int[0][];             // pan, tilt, dim, r, g, b, w de chaque projecteur
    private float hue = 0.9f, hueBeat = 0f, mid = 0f, high = 0f, amp = 0.4f;
    private int beats = 0;
    private boolean newBeat = false;
    private static final String[] FREE_SHAPES = {"circle", "eight", "ballyhoo", "line2", "orbit", "lissajous", "pendulum", "flower"};
    private long clockM = System.currentTimeMillis(), clockC = clockM, lastTick = 0;
    private float mix = 0, env = 0, pulse = 0, energy = 0;
    private int lastBeat = -1;
    private long silentSince = 0;
    private long replyAt = 0;
    private boolean replugTried = false;

    DmxOutput(Context c, BleStrip.PermissionAsker asker) {
        ctx = c.getApplicationContext();
        usb = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        strip = new BleStrip(ctx, asker);
        audio.start();
        IntentFilter f = new IntentFilter(ACTION_PERM);
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED);
        else ctx.registerReceiver(rx, f);
    }

    /** Statut affiché dans l'admin : « ok » ou le problème de l'adaptateur DMX, + le ruban s'il est utilisé. */
    String status() {
        String s = strip.used() ? status + " · ruban : " + strip.status() : status;
        if (audio.fresh(System.currentTimeMillis())) s += " · son : " + (musicOn ? "en rythme" : "reçu (ambiance sans musique)");
        return s;
    }

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)) { closeUsb(); status = "adaptateur débranché"; }
            else connect();   // branché, ou autorisation accordée
        }
    };

    /** Cherche l'adaptateur FTDI et l'ouvre (demande l'autorisation si besoin). */
    synchronized void connect() {
        if (conn != null) return;
        try {
            UsbDevice dev = null;
            for (UsbDevice d : usb.getDeviceList().values()) if (d.getVendorId() == FTDI_VID) { dev = d; break; }
            if (dev == null) { status = "aucun adaptateur"; return; }
            if (!usb.hasPermission(dev)) {
                status = "autorisation USB demandée (valider sur l'écran)";
                long now = System.currentTimeMillis();
                if (now - lastPerm < 60000) return;     // pas plus d'une demande par minute
                // Au démarrage, Android donne lui-même l'autorisation à l'appli par défaut de l'adaptateur :
                // on lui laisse 25 s avant d'afficher la fenêtre (le chien de garde réessaie toutes les 10 s)
                if (now - createdAt < 25000) { status = "adaptateur détecté, autorisation en attente"; return; }
                // Boîtier rooté : on « débranche / rebranche » l'adaptateur par logiciel. Android renvoie
                // alors l'événement de branchement → autorisation donnée à l'appli par défaut, sans fenêtre
                // (ou fenêtre avec la case « Toujours », au lieu de la demande qui revient à chaque démarrage).
                if (!replugTried) {
                    replugTried = true;
                    lastPerm = now - 45000;   // sans root : la fenêtre classique s'affiche ~15 s plus tard
                    new Thread(() -> {
                        if (Root.available()) Root.run("for d in /sys/bus/usb/devices/*; do "
                                + "[ \"$(cat $d/idVendor 2>/dev/null)\" = 0403 ] && { echo 0 > $d/authorized; sleep 1; echo 1 > $d/authorized; }; done", 15);
                    }).start();
                    return;
                }
                lastPerm = now;
                int fl = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
                Intent pi = new Intent(ACTION_PERM).setPackage(ctx.getPackageName());
                usb.requestPermission(dev, PendingIntent.getBroadcast(ctx, 0, pi, fl));
                return;
            }
            UsbInterface itf = dev.getInterface(0);
            UsbEndpoint ep = null;
            for (int k = 0; k < itf.getEndpointCount(); k++) {
                UsbEndpoint e = itf.getEndpoint(k);
                if (e.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK && e.getDirection() == UsbConstants.USB_DIR_OUT) ep = e;
            }
            UsbDeviceConnection c = usb.openDevice(dev);
            if (c == null || ep == null) { status = "adaptateur illisible"; return; }
            if (!c.claimInterface(itf, true)) { c.close(); status = "adaptateur occupé"; return; }
            iface = itf.getId() + 1;  // index FTDI (port A = 1)
            ctl(c, REQ_RESET, 0);                 // remise à zéro
            ctl(c, REQ_FLOW, 0);                  // pas de contrôle de flux
            ctl(c, REQ_BAUD, 12);                 // 3 MHz / 12 = 250 000 bauds
            ctl(c, REQ_DATA, DATA_8N2);
            conn = c; out = ep; fails = 0;
            status = "ok";
            start();
        } catch (Throwable t) { status = "erreur : " + t.getMessage(); closeUsb(); }
    }

    private int ctl(UsbDeviceConnection c, int req, int val) {
        return c.controlTransfer(0x40, req, val, iface, null, 0, 1000);
    }

    /** Boucle de calcul (≈ 30 fois / s) : tourne dès qu'il y a une ambiance, avec ou sans adaptateur DMX. */
    private synchronized void start() {
        if (running) return;
        running = true;
        loop = new Thread(() -> {
            while (running) {
                long t0 = System.currentTimeMillis();
                try { tick(); } catch (Throwable e) { status = "erreur d'envoi"; closeUsb(); }
                long dt = System.currentTimeMillis() - t0;
                try { Thread.sleep(Math.max(5, 33 - dt)); } catch (InterruptedException ie) { break; }
            }
        }, "waf-dmx");
        loop.setPriority(Thread.MAX_PRIORITY);
        loop.start();
    }

    private void tick() {
        Step st;
        float[] follow = null;
        synchronized (lock) { st = computeFrame(); if (st.map != null && !st.sOff) follow = lyresColor(st.map); }
        // Ruban LED
        if (strip.used()) {
            if (st.sOff || (st.s == null && follow == null)) strip.push(0, 0, 0, false);
            else if (follow != null) {
                // Suit les lyres : même couleur que ce qu'elles affichent vraiment, fondus et séquences compris
                for (int i = 0; i < 3; i++) sCur[i] += (follow[i] - sCur[i]) * 0.5f;
                strip.push(Math.round(sCur[0]), Math.round(sCur[1]), Math.round(sCur[2]), true);
            } else {
                // Effet propre au ruban (canaux virtuels 1-3 = rouge, vert, bleu ; 4 = intensité)
                float[] v = st.s.compute(System.currentTimeMillis());
                float k = v[4] / 255f;
                for (int i = 0; i < 3; i++) sCur[i] += (v[i + 1] * k - sCur[i]) * 0.25f;   // lissage : pas d'à-coups
                strip.push(Math.round(sCur[0]), Math.round(sCur[1]), Math.round(sCur[2]), true);
            }
        }
        // Lyres
        UsbDeviceConnection c = conn; UsbEndpoint e = out;
        if (c == null || e == null) {
            // Chien de garde : adaptateur absent ou perdu → on réessaie toutes les 10 s
            long now = System.currentTimeMillis();
            if (now - lastTry > 10000) { lastTry = now; connect(); }
            return;
        }
        // BREAK (≥ 88 µs) puis MARK AFTER BREAK, puis la trame
        int a = ctl(c, REQ_DATA, DATA_8N2 | BREAK_ON);
        try { Thread.sleep(1); } catch (InterruptedException ignored) {}
        int b = ctl(c, REQ_DATA, DATA_8N2);
        int n = c.bulkTransfer(e, frame, frame.length, 200);
        if (a < 0 || b < 0 || n < frame.length) {
            // ≈ 1 s d'envois ratés : la liaison USB est morte (faux contact, veille USB…) → on referme et on rouvre
            if (++fails >= 30) {
                closeUsb(); reconnects++; lastTry = System.currentTimeMillis() - 8000;   // nouvel essai dans ≈ 2 s
                status = "liaison perdue, reconnexion… (" + reconnects + ")";
            }
        } else if (fails > 0) {
            fails = 0;
            if (!"ok".equals(status)) status = "ok";
        }
    }

    /**
     * Couleur moyenne des lyres allumées, lue sur la trame DMX envoyée (blanc ajouté au RVB,
     * intensité appliquée), puis ravivée : la composante la plus forte prend la luminosité
     * de la lyre la plus lumineuse (sinon un mélange de couleurs donne un gris terne).
     */
    private float[] lyresColor(int[][] map) {
        float r = 0, g = 0, b = 0, peak = 0; int n = 0;
        for (int[] f : map) {
            float w = f[3] > 0 ? cur[f[3]] : 0;
            float k = f[4] > 0 ? cur[f[4]] / 255f : 1f;
            float fr = Math.min(255, ((f[0] > 0 ? cur[f[0]] : 0) + w)) * k;
            float fg = Math.min(255, ((f[1] > 0 ? cur[f[1]] : 0) + w)) * k;
            float fb = Math.min(255, ((f[2] > 0 ? cur[f[2]] : 0) + w)) * k;
            float mx = Math.max(fr, Math.max(fg, fb));
            if (mx < 3) continue;                       // lyre éteinte : ne compte pas
            r += fr; g += fg; b += fb; n++; peak = Math.max(peak, mx);
        }
        if (n == 0) return new float[]{0, 0, 0};
        r /= n; g /= n; b /= n;
        float mx = Math.max(r, Math.max(g, b));
        float k = mx > 0 ? peak / mx : 0;
        return new float[]{r * k, g * k, b * k};
    }

    /** Valeurs du moment : étape en cours (séquence) + fondu depuis l'ambiance précédente. */
    private Step computeFrame() {
        long now = System.currentTimeMillis();
        int idx = 0;
        if (steps.length > 1 && total > 0) {
            long t = (now - seqStart) % total, acc = 0;
            for (int i = 0; i < steps.length; i++) { acc += steps[i].dur; if (t < acc) { idx = i; break; } }
            if (idx != curStep) {                                   // étape suivante : fondu depuis l'affiché
                curStep = idx;
                System.arraycopy(cur, 0, from, 0, cur.length);
                fadeStart = now; fadeMs = steps[idx].fade;
            }
        }
        Step st = steps[idx];
        float[] target = music(st.p, now);
        float p = fadeMs <= 0 ? 1f : Math.min(1f, (now - fadeStart) / (float) fadeMs);
        frame[0] = 0;
        for (int i = 1; i <= 512; i++) {
            int cv = st.p.curve[i];
            cur[i] = (cv == 5 || cv == 6) ? target[i] : from[i] + (target[i] - from[i]) * p;   // canaux « à crans » : pas de fondu
            frame[i] = (byte) safe(st.p.curve[i], Math.round(Math.max(0, Math.min(255, cur[i]))));
        }
        for (int i = 3; i <= 512; i++) {                 // vitesse Nicols : dépend du mode réellement envoyé
            if (st.p.curve[i] == 4) {
                int m = 0;                                // canal « Mode » le plus proche avant (2 canaux avant en 4 ch, 8 en 10 ch)
                for (int j = i - 1; j >= Math.max(1, i - 12); j--) if (st.p.curve[j] == 5) { m = frame[j] & 0xff; break; }
                if (m < 120 || m > 239) frame[i] = 0;
            }
        }
        return st;
    }

    /**
     * Mode musique : les horloges des mouvements et des couleurs accélèrent avec l'énergie
     * et sur chaque temps fort (« poussée » qui retombe en 0,3 s), et l'intensité respire
     * avec les basses, sans jamais descendre sous (1 − profondeur) : pas de flash, pas de noir.
     */
    private float[] music(DmxProgram p, long now) {
        long dt = lastTick == 0 ? 33 : Math.max(0, Math.min(200, now - lastTick));
        lastTick = now;
        boolean fresh = audio.fresh(now);
        float lv = fresh ? audio.lvl : 0;
        if (lv < 0.03f) { if (silentSince == 0) silentSince = now; } else silentSince = 0;
        boolean active = musicOn && fresh && (silentSince == 0 || now - silentSince < 1500);
        // Entrée / sortie du mode musique en douceur (≈ 1 s)
        mix += ((active ? 1f : 0f) - mix) * Math.min(1f, dt / 1000f * 2.5f);
        if (mix < 0.002f) mix = 0;
        float a = Math.min(1f, dt / 33f);
        env += ((fresh ? audio.bass : 0) - env) * 0.45f * a;              // basses lissées
        energy += (lv - energy) * 0.15f * a;                              // énergie générale (lente)
        int b = audio.beatSeq;
        newBeat = false;
        if (fresh && b != lastBeat) { if (lastBeat >= 0) { pulse = 1f; newBeat = true; } lastBeat = b; }
        pulse *= (float) Math.exp(-dt / 300.0);
        float rm = 1f + mix * mMove * (1.3f * energy + 0.9f * pulse);
        float rc = 1f + mix * mColor * (1.0f * energy + 3.0f * pulse);
        clockM += Math.round(dt * Math.min(4f, rm));
        clockC += Math.round(dt * Math.min(5f, rc));
        if (now - replyAt > 1000) { replyAt = now; audio.setReply((musicOn ? "musique" : "normal") + "|" + (active ? 1 : 0) + "|" + status); }
        float[] t = p.compute(clockM, clockC);
        if (mix > 0 && mFree) free(t, dt, now);
        if (mix > 0) {
            float k = 1f - mDepth * mix * (1f - Math.max(0f, Math.min(1f, env)));
            for (int[] f : (mFree && mFx.length > 0 ? mFx : p.fixtures())) {
                if (f[2] > 0) { t[f[2]] *= k; continue; }                 // canal intensité
                for (int j = 3; j <= 6; j++) if (f[j] > 0) t[f[j]] *= k;  // sinon on assombrit la couleur
            }
        }
        return t;
    }

    /**
     * Style « libre » : les couleurs viennent du son (basses → rouge / rose, médiums → orange / jaune,
     * aigus → bleu / cyan), la teinte avance sur chaque temps fort et se décale d'une lyre à l'autre ;
     * le mouvement grandit avec l'énergie et change de forme toutes les 32 temps.
     * Tout est lissé (≈ 0,5 s pour la couleur) : pas de saut de couleur, pas de flash.
     */
    private void free(float[] t, long dt, long now) {
        float a = Math.min(1f, dt / 33f);
        boolean fr = audio.fresh(now);
        mid += ((fr ? audio.mid : 0) - mid) * 0.2f * a;
        high += ((fr ? audio.high : 0) - high) * 0.2f * a;
        if (newBeat) { hueBeat += 0.07f; beats++; }                 // nouveau temps fort
        // Teinte : moyenne « circulaire » des 3 couleurs, pondérée par la force de chaque bande
        double wb = env + 0.05, wm = mid, wh = high;
        double x = wb * Math.cos(2 * Math.PI * 0.95) + wm * Math.cos(2 * Math.PI * 0.11) + wh * Math.cos(2 * Math.PI * 0.58);
        double y = wb * Math.sin(2 * Math.PI * 0.95) + wm * Math.sin(2 * Math.PI * 0.11) + wh * Math.sin(2 * Math.PI * 0.58);
        float target = (float) (((Math.atan2(y, x) / (2 * Math.PI)) + 1) % 1.0 + hueBeat) % 1f;
        float d = target - hue; if (d > 0.5f) d -= 1f; if (d < -0.5f) d += 1f;
        hue = (hue + d * Math.min(1f, dt / 500f) + 1f) % 1f;               // la couleur glisse vers la cible
        amp += ((0.35f + 0.65f * Math.min(1f, energy * 1.4f)) - amp) * Math.min(1f, dt / 800f);
        String shape = FREE_SHAPES[(beats / 32) % FREE_SHAPES.length];
        int n = mFx.length;
        double ph = 2 * Math.PI * (clockM % 12000) / 12000.0;
        for (int i = 0; i < n; i++) {
            int[] f = mFx[i];
            float[] c = hsv((hue + (n > 1 ? i * 0.08f : 0)) % 1f);
            float wv = Math.max(0, high - 0.6f) * 2.5f * 255f * 0.5f;      // aigus très présents : un peu de blanc
            blend(t, f[3], c[0]); blend(t, f[4], c[1]); blend(t, f[5], c[2]); blend(t, f[6], Math.min(255, wv));
            if (f[2] > 0) blend(t, f[2], 255);
            if (f[0] > 0 || f[1] > 0) {
                double[] xy = DmxProgram.shape(shape, ph + i * Math.PI / Math.max(1, n) * 2, ph * 1.7 + i);
                blend(t, f[0], 127 + 110 * amp * xy[0]);
                blend(t, f[1], 127 + 110 * amp * xy[1]);
            }
        }
    }

    private void blend(float[] t, int ch, double v) {
        if (ch < 1 || ch > 512) return;
        t[ch] = (float) (t[ch] * (1 - mix) + Math.max(0, Math.min(255, v)) * mix);
    }

    private static float[] hsv(float h) {
        double r, g, b; int k = (int) (h * 6); double f = h * 6 - k;
        switch (k % 6) {
            case 0: r = 1; g = f; b = 0; break;
            case 1: r = 1 - f; g = 1; b = 0; break;
            case 2: r = 0; g = 1; b = f; break;
            case 3: r = 0; g = 1 - f; b = 1; break;
            case 4: r = f; g = 0; b = 1; break;
            default: r = 1; g = 0; b = 1 - f;
        }
        return new float[]{(float) (r * 255), (float) (g * 255), (float) (b * 255)};
    }

    /**
     * Protection anti-stroboscope, appliquée APRÈS les fondus (sinon un fondu de 134 à 255
     * traverserait la zone strobe) :
     *  1 = obturateur (UKing) : 0 → noir, 1-249 → 8-134 (gradateur), ≥ 250 → 255 (ouvert) ;
     *  2 = couleur macro plafonnée à 231 (au-delà : sauts de couleurs) ;
     *  3 = toujours 0 (mode auto / son, reset) ;
     *  4 = vitesse Nicols : gardée seulement si le canal « Mode » (le plus proche avant) est en chenillard (120-239),
     *      sinon 0 (en mode motif, ce canal est un stroboscope) ;
     *  5 = mode Nicols plafonné à 239 (sans fondu) ;
     *  6 = choix de motif / chenillard : sans fondu (sinon on verrait défiler tous les motifs) ;
     *  7 = mode Nicols 10 canaux : toujours 128 (contrôle manuel ; ni noir forcé, ni mode micro).
     */
    static int safe(int curve, int v) {
        switch (curve) {
            case 1: return v <= 0 ? 0 : (v >= 250 ? 255 : 8 + Math.round((v - 1) * 126f / 248f));
            case 2: return Math.min(v, 231);
            case 3: return 0;
            case 5: return Math.min(v, 239);          // Nicols : jamais le mode autonome
            case 7: return 128;                       // Nicols 10 canaux : toujours en contrôle manuel
            default: return v;
        }
    }

    private static Step step(JSONObject program, JSONObject strip, long dur, long fade) {
        Step s = new Step();
        s.p = new DmxProgram(program);
        s.sOff = strip != null && strip.optBoolean("off", false);
        s.s = strip != null && !s.sOff ? new DmxProgram(strip) : null;
        JSONArray m = strip != null && strip.optBoolean("follow", false) ? strip.optJSONArray("map") : null;
        if (m != null && m.length() > 0) {
            s.map = new int[m.length()][];
            for (int i = 0; i < m.length(); i++) {
                JSONObject x = m.optJSONObject(i);
                if (x == null) x = new JSONObject();
                s.map[i] = new int[]{x.optInt("r"), x.optInt("g"), x.optInt("b"), x.optInt("w"), x.optInt("dim")};
            }
        }
        s.dur = Math.max(1000, dur);
        s.fade = Math.max(0, Math.min(30000, fade));
        return s;
    }

    /**
     * Nouvelle ambiance : JSON simple {"1":255,…}, programme animé (voir DmxProgram),
     * ou séquence {"seq":[{"program":{…},"strip":{…},"dur":60000,"fade":2000},…]}.
     * "strip" : réglages du ruban LED ({"off":true} = éteint ; absent = ruban non utilisé).
     */
    void set(String json, int fade) {
        JSONObject o;
        try { o = new JSONObject(json == null ? "{}" : json); } catch (Throwable ignored) { return; }
        Step[] ns;
        JSONArray seq = o.optJSONArray("seq");
        JSONObject stripCfg = o.optJSONObject("strip");
        JSONObject mu = o.optJSONObject("music");
        musicOn = mu != null;
        if (mu != null) {
            mDepth = (float) Math.max(0, Math.min(0.75, mu.optDouble("depth", 0.55)));
            mMove = (float) Math.max(0, Math.min(2, mu.optDouble("move", 1)));
            mColor = (float) Math.max(0, Math.min(2, mu.optDouble("color", 1)));
            mFree = "libre".equals(mu.optString("style", "tempo"));
            JSONArray mf = mu.optJSONArray("fx");
            if (mf != null) {
                int[][] l = new int[mf.length()][];
                for (int i = 0; i < mf.length(); i++) {
                    JSONObject x = mf.optJSONObject(i);
                    if (x == null) x = new JSONObject();
                    l[i] = new int[]{x.optInt("pan"), x.optInt("tilt"), x.optInt("dim"), x.optInt("r"), x.optInt("g"), x.optInt("b"), x.optInt("w")};
                }
                mFx = l;
            }
        } else mFree = false;
        if (seq != null && seq.length() > 0) {
            java.util.ArrayList<Step> l = new java.util.ArrayList<>();
            for (int i = 0; i < seq.length(); i++) {
                JSONObject it = seq.optJSONObject(i);
                if (it == null) continue;
                JSONObject pr = it.optJSONObject("program");
                JSONObject so = it.optJSONObject("strip");
                if (stripCfg == null && so != null) stripCfg = so;
                l.add(step(pr != null ? pr : new JSONObject(), so, it.optLong("dur", 60000), it.optLong("fade", 2000)));
            }
            ns = l.isEmpty() ? new Step[]{step(null, null, 60000, 0)} : l.toArray(new Step[0]);
        } else {
            ns = new Step[]{step(o, stripCfg, 60000, 0)};
        }
        long tot = 0; for (Step s : ns) tot += s.dur;
        synchronized (lock) {
            System.arraycopy(cur, 0, from, 0, cur.length);   // on part de ce qui est affiché
            steps = ns; total = tot; curStep = 0;
            seqStart = System.currentTimeMillis();
            fadeMs = Math.max(0, Math.min(30000, fade));
            fadeStart = seqStart;
        }
        strip.configure(stripCfg != null, stripCfg != null ? stripCfg.optString("name", "") : "", stripCfg != null ? stripCfg.optInt("bright", 100) : 100, stripCfg != null ? stripCfg.optString("order", "rgb") : "rgb", stripCfg != null && stripCfg.optInt("noblue", 0) == 1);
        if (conn == null) connect();
        start();
    }

    // ── Ruban LED depuis le menu de la box ──
    String stripStatus() { return strip.used() ? strip.status() : "non utilisé (à activer dans l'admin, ou « Ruban LED » ici)"; }
    boolean stripConnected() { return strip.connected(); }
    void stripConnect() { strip.manualConnect(); start(); }
    void stripTest() { strip.test(); start(); }

    private synchronized void closeUsb() {
        try { if (conn != null) conn.close(); } catch (Throwable ignored) {}
        conn = null; out = null; fails = 0;
    }

    synchronized void close() {
        running = false;
        if (loop != null) loop.interrupt();
        loop = null;
        closeUsb();
    }

    void destroy() {
        close();
        audio.stop();
        strip.disconnect();
        try { ctx.unregisterReceiver(rx); } catch (Throwable ignored) {}
    }
}
