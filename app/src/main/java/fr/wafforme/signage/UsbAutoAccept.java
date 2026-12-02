package fr.wafforme.signage;

import android.accessibilityservice.AccessibilityService;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;

/**
 * Valide tout seul la fenêtre « Autoriser WAF Signage à accéder à l'adaptateur USB ? »
 * (coche « Toujours » puis OK) — utile sur les boîtiers qui oublient l'autorisation
 * à chaque démarrage. N'agit QUE sur cette fenêtre système, et seulement si elle
 * concerne WAF Signage. Activé par ADB (OPTIMISER-BOX.bat).
 */
public class UsbAutoAccept extends AccessibilityService {
    private final Handler h = new Handler(Looper.getMainLooper());
    private long last = 0;

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e == null || e.getPackageName() == null || !"com.android.systemui".contentEquals(e.getPackageName())) return;
        long now = System.currentTimeMillis();
        if (now - last < 1500) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || !isUsbDialog(root)) return;
        last = now;
        // 1) Cocher « Toujours / Utiliser par défaut »
        for (AccessibilityNodeInfo n : find(root, "android.widget.CheckBox"))
            if (n.isCheckable() && !n.isChecked()) n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        // 2) Puis OK (bouton positif)
        h.postDelayed(() -> {
            AccessibilityNodeInfo r = getRootInActiveWindow();
            if (r == null) return;
            List<AccessibilityNodeInfo> ok = r.findAccessibilityNodeInfosByViewId("android:id/button1");
            if (ok != null && !ok.isEmpty()) ok.get(0).performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }, 400);
    }

    /** Fenêtre d'autorisation USB qui mentionne WAF Signage ? */
    private boolean isUsbDialog(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> waf = root.findAccessibilityNodeInfosByText("WAF Signage");
        if (waf == null || waf.isEmpty()) return false;
        List<AccessibilityNodeInfo> ok = root.findAccessibilityNodeInfosByViewId("android:id/button1");
        if (ok == null || ok.isEmpty()) return false;
        for (String k : new String[]{"USB", "FT232", "FTDI", "périphérique", "device"}) {
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByText(k);
            if (l != null && !l.isEmpty()) return true;
        }
        return false;
    }

    private static java.util.ArrayList<AccessibilityNodeInfo> find(AccessibilityNodeInfo n, String cls) {
        java.util.ArrayList<AccessibilityNodeInfo> out = new java.util.ArrayList<>();
        if (n == null) return out;
        if (n.getClassName() != null && cls.contentEquals(n.getClassName())) out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) out.addAll(find(n.getChild(i), cls));
        return out;
    }

    @Override public void onInterrupt() {}
}
