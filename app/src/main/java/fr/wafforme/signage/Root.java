package fr.wafforme.signage;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Accès root (boîtiers « rootés » : su présent). Permet ce qu'Android interdit
 * normalement à une appli : mise à jour vraiment silencieuse, vrai redémarrage
 * du boîtier. Sans root, tout continue de marcher comme avant (repli).
 */
public final class Root {
    private static Boolean ok = null;
    private Root() {}

    /** true si « su » existe et donne bien les droits root (résultat mis en cache). */
    public static synchronized boolean available() {
        if (ok != null) return ok;
        boolean bin = false;
        for (String p : new String[]{"/system/xbin/su", "/system/bin/su", "/sbin/su", "/su/bin/su", "/debug_ramdisk/su", "/system/sbin/su", "/vendor/bin/su"}) {
            if (new File(p).exists()) { bin = true; break; }
        }
        ok = bin && run("id", 8).contains("uid=0");
        return ok;
    }

    /** Exécute une commande en root, renvoie sa sortie (vide si échec / délai dépassé). */
    public static String run(String cmd, int timeoutSec) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec("su");
            try (OutputStream os = p.getOutputStream()) {
                os.write((cmd + "\nexit\n").getBytes("UTF-8"));
                os.flush();
            }
            // (waitFor avec délai n'existe qu'à partir d'Android 8 → attente manuelle)
            long end = System.currentTimeMillis() + timeoutSec * 1000L;
            while (true) {
                try { p.exitValue(); break; } catch (IllegalThreadStateException running) {
                    if (System.currentTimeMillis() > end) { p.destroy(); return ""; }
                    Thread.sleep(100);
                }
            }
            StringBuilder sb = new StringBuilder();
            try (InputStream in = p.getInputStream()) {
                byte[] b = new byte[4096]; int n;
                while ((n = in.read(b)) > 0) sb.append(new String(b, 0, n, "UTF-8"));
            }
            return sb.toString();
        } catch (Throwable t) {
            if (p != null) try { p.destroy(); } catch (Throwable ignored) {}
            return "";
        }
    }

    /** Lance une commande root en arrière-plan, qui survit à l'arrêt de l'appli. */
    public static void spawn(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec("su");
            try (OutputStream os = p.getOutputStream()) {
                os.write(("nohup sh -c '" + cmd.replace("'", "'\\''") + "' >/dev/null 2>&1 &\nexit\n").getBytes("UTF-8"));
                os.flush();
            }
        } catch (Throwable ignored) {}
    }
}
