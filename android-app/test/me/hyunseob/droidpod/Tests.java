package me.hyunseob.droidpod;

/** Runs the plain-JVM tests: android-app/test.sh. */
public final class Tests {
    public static void main(String[] args) throws Exception {
        LocalLinkTest.run();
        SafeUrlsTest.run();
        SetupExtrasTest.run();
        GuardTextTest.run();
        SensitiveAppsTest.run();
        OperationLogTest.run();
        BridgeStateTest.run();
        RulesTest.run();
        UpdateRulesTest.run();
        MainUiTest.run();
        VolumePauseTest.run();
        SelectorTest.run();
        ListMergeTest.run();
        KakaoReminderCoreTest.run();
        FileRulesTest.run();
        System.out.println(Check.checks + " checks, " + Check.failures + " failed");
        if (Check.failures > 0) System.exit(1);
    }
}
