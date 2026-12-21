package me.hyunseob.droidpod;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What an update is, worked out without touching Android: where releases
 * live, which one is newer, which file fits the phone, and what the result
 * codes are called. {@link Updater} does the downloading and installing.
 *
 * <p>Every address here is a constant or is built from a version that passed
 * {@link #versionOfRelease}. Nothing a remote client, an intent or the server
 * sends may become part of one.
 */
final class UpdateRules {
    private UpdateRules() {
    }

    static final String RELEASES = "https://github.com/raisiz442-svg/droidpod/releases";
    /** Redirects to the latest release that is neither a draft nor a pre-release. Unlike GitHub's API, it has no hourly limit per address. */
    static final String LATEST = RELEASES + "/latest";
    static final String SUMS_FILE = "SHA256SUMS.txt";

    /**
     * SHA-256 of the personal release certificate for this fork.
     */
    static final String RELEASE_CERT = "6381eb8a665522f26ab9fa2a5ce4d3c8157679b74ee63bcf28dd89c40d1a12ff";

    // What an update is doing, as BridgeState.updatePhase and phone_status.update.state say it.
    static final String IDLE = "idle";
    static final String DOWNLOADING = "downloading";
    static final String INSTALLING = "installing";
    /** Android wants the user to confirm in a window of its own. */
    static final String CONFIRM = "waiting_for_confirmation";

    // Why an update cannot start.
    static final String NOT_OFFICIAL = "update_not_official";
    static final String AGENTS_OFF = "update_agents_off";
    static final String PERMISSION_MISSING = "update_permission_missing";
    static final String RUNNING = "update_running";

    // Why a check or an update failed.
    static final String CHECK_FAILED = "update_check_failed";
    static final String DOWNLOAD_FAILED = "update_download_failed";
    static final String NO_APK = "update_no_apk";
    static final String VERIFY_FAILED = "update_verify_failed";
    static final String STORAGE_FULL = "update_storage_full";
    static final String DECLINED = "update_declined";
    static final String CANCELLED = "update_cancelled";
    static final String INSTALL_FAILED = "update_install_failed";

    private static final Pattern VERSION = Pattern.compile("(\\d{1,6})\\.(\\d{1,6})\\.(\\d{1,6})");
    private static final Pattern RELEASE_PAGE =
            Pattern.compile(Pattern.quote(RELEASES + "/tag/v") + "(" + VERSION.pattern() + ")");
    private static final Pattern SUM_LINE = Pattern.compile("([0-9a-fA-F]{64}) [ *](\\S+)");

    /** The version of the release page GitHub redirected to, or "" when it is anything else. */
    static String versionOfRelease(String location) {
        Matcher m = location == null ? null : RELEASE_PAGE.matcher(location);
        return m != null && m.matches() ? m.group(1) : "";
    }

    /** Whether candidate is a later version than current. False when either is not a plain x.y.z. */
    static boolean newer(String candidate, String current) {
        Matcher a = VERSION.matcher(candidate == null ? "" : candidate);
        Matcher b = VERSION.matcher(current == null ? "" : current);
        if (!a.matches() || !b.matches()) return false;
        for (int i = 1; i <= 3; i++) {
            int diff = Integer.compare(Integer.parseInt(a.group(i)), Integer.parseInt(b.group(i)));
            if (diff != 0) return diff > 0;
        }
        return false;
    }

    /** The APK of a release for a phone with these ABIs, best first, or "" when there is none. */
    static String apkName(String version, String[] abis) {
        for (String abi : abis) {
            if ("arm64-v8a".equals(abi)) return "droidpod-v" + version + ".apk";
            if ("armeabi-v7a".equals(abi)) return "droidpod-v" + version + "-armeabi-v7a.apk";
            if ("x86_64".equals(abi)) return "droidpod-v" + version + "-x86_64.apk";
        }
        return "";
    }

    static String downloadUrl(String version, String file) {
        return RELEASES + "/download/v" + version + "/" + file;
    }

    /** The SHA-256 that a release's SHA256SUMS.txt gives for file, in lower case, or "" when it is not listed. */
    static String sumOf(String sums, String file) {
        for (String line : sums.split("\r?\n")) {
            Matcher m = SUM_LINE.matcher(line.trim());
            if (m.matches() && m.group(2).equals(file)) return m.group(1).toLowerCase(java.util.Locale.ROOT);
        }
        return "";
    }
}
