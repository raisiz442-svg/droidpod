package me.hyunseob.droidpod;

import java.util.ArrayList;
import java.util.List;

/**
 * What phone_status lists under issues: each permission or setup check that
 * needs the user, with what they have to do about it. Nothing here touches
 * Android; the service asks Android for the flags.
 */
final class StatusIssues {
    private StatusIssues() {
    }

    static final class Issue {
        final String code;
        final String userAction;

        private Issue(String code, String userAction) {
            this.code = code;
            this.userAction = userAction;
        }
    }

    /** @param nowSeconds the wall clock, in seconds since the epoch */
    static List<Issue> collect(
            BridgeState st,
            boolean accessibilityEnabled,
            Boolean accessibilityConfigured,
            boolean notifListenerEnabled,
            boolean notifListenerGranted,
            boolean batteryOptIgnored,
            boolean postNotifsGranted,
            long nowSeconds) {
        List<Issue> issues = new ArrayList<>();
        if (!accessibilityEnabled && Boolean.TRUE.equals(accessibilityConfigured)) {
            issues.add(new Issue("accessibility_unbound",
                    "DroidPod is enabled in Accessibility but not connected. Wait a moment. If it stays disconnected, ask the owner to turn DroidPod off and back on in Accessibility settings."));
        } else if (!accessibilityEnabled && accessibilityConfigured == null) {
            issues.add(new Issue("accessibility_unavailable",
                    "DroidPod is disconnected and could not read its Accessibility setting. Ask the owner to check it on the phone."));
        } else if (!accessibilityEnabled) {
            issues.add(new Issue("accessibility_disabled",
                    "Enable DroidPod under Settings > Accessibility (on Android 13+, first open App info > menu > Allow restricted settings)."));
        }
        if (!notifListenerEnabled && notifListenerGranted) {
            issues.add(new Issue("notification_listener_unbound",
                    "Notification access is granted for DroidPod, but Android has not connected the listener. Right after an update this can take a moment. If it stays, turn Notification access for DroidPod off and on again under Settings > Notifications > Notification access."));
        } else if (!notifListenerEnabled) {
            issues.add(new Issue("notification_listener_disabled",
                    "Enable Notification access for DroidPod under Settings > Notifications > Notification access."));
        }
        if (!batteryOptIgnored) {
            issues.add(new Issue("battery_optimization_active",
                    "Set DroidPod battery usage to Unrestricted under Settings > Apps > DroidPod > Battery so Android does not stop it in the background."));
        }
        if (st.tsKeyExpired) {
            issues.add(new Issue("tailscale_key_expired",
                    "The Tailscale node key expired. Open DroidPod to sign in again and disable key expiry in the Tailscale admin console."));
        } else if (st.tsKeyExpiringSoon && st.tsKeyExpiryAt > 0L) {
            int days = Alerts.daysUntilKeyExpiry(st.tsKeyExpiryAt, nowSeconds);
            issues.add(new Issue("tailscale_key_expiring_soon",
                    "Tailscale node key expires in " + days + " day(s). Disable key expiry for this device in the Tailscale admin console."));
        }
        if (!st.recentBackgroundKillNotice.isEmpty()) {
            issues.add(new Issue("background_kill_detected", st.recentBackgroundKillNotice));
        }
        if (!postNotifsGranted) {
            issues.add(new Issue("post_notifications_denied",
                    "Allow notifications for DroidPod under Settings > Apps > DroidPod > Notifications so the foreground service status stays visible."));
        }
        if (!st.setupError.isEmpty()) {
            issues.add(new Issue("tailscale_setup_incomplete",
                    "Finish Tailscale setup in the DroidPod app: " + st.setupError));
        }
        return issues;
    }
}
