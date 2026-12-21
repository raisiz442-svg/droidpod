package me.hyunseob.droidpod;

import android.app.Application;
import android.content.SharedPreferences;
import android.util.Log;
import java.util.Arrays;

public final class DroidPodApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        // Run before any service, even when Android starts us without an activity.
        initializeGuard(getSharedPreferences(Prefs.PREFS, MODE_PRIVATE));
        Diagnostics.appStarted(this);
    }

    static void initializeGuard(SharedPreferences prefs) {
        String marker = "guard_owner_rules_v1";
        if (prefs.getBoolean(marker, false)) return;
        SharedPreferences.Editor editor = prefs.edit();
        // A fresh install has no DroidPod settings yet. Mark it before setup writes any.
        if (!prefs.getAll().isEmpty()) {
            String saved = prefs.getString(Prefs.KEY_GUARD_APPS, "");
            editor.putString(Prefs.KEY_GUARD_APPS, SensitiveApps.migrate(saved, Arrays.asList(
                    // Frozen pre-migration snapshot. Never add packages here.
                    "com.x8bit.bitwarden",
                    "com.onepassword.android",
                    "com.agilebits.onepassword",
                    "com.lastpass.lpandroid",
                    "com.dashlane",
                    "keepass2android.*",
                    "com.kunzisoft.keepass.*",
                    "proton.android.pass",
                    "com.google.android.apps.authenticator2",
                    "com.authy.authy",
                    "com.azure.authenticator",
                    "com.duosecurity.duomobile",
                    "com.beemdevelopment.aegis",
                    "org.fedorahosted.freeotp",
                    "com.yubico.yubioath",
                    "com.bitwarden.authenticator",
                    "com.twofasapp",
                    "com.okta.android.auth",
                    "com.google.android.apps.walletnfcrel",
                    "com.samsung.android.spay",
                    "com.paypal.android.p2pmobile",
                    "com.venmo",
                    "com.squareup.cash",
                    "com.revolut.revolut",
                    "com.transferwise.android",
                    "com.kakaopay.app",
                    "com.coinbase.android",
                    "io.metamask",
                    "com.wallet.crypto.trustapp",
                    "com.binance.dev",
                    "viva.republica.toss",
                    "com.kakaobank.channel",
                    "com.kbankwith.smartbank",
                    "com.kbstar.*",
                    "com.kbcard.*",
                    "com.shinhan.*",
                    "com.wooribank.*",
                    "com.hanabank.*",
                    "com.ibk.*",
                    "nh.smart.*",
                    "com.chase.*",
                    "com.wf.wellsfargomobile",
                    "com.infonow.bofa",
                    "com.citi.citimobile",
                    "com.eg.android.AlipayGphone",
                    "com.unionpay",
                    "com.chinatelecom.bestpayclient",
                    "com.jd.jrapp",
                    "com.huawei.wallet",
                    "com.icbc",
                    "com.chinamworld.main",
                    "com.android.bankabc",
                    "com.chinamworld.bocmbci",
                    "com.cmbchina.ccd.pluto.cmbActivity",
                    "cmb.pb",
                    "com.bankcomm.Bankcomm",
                    "com.yitong.mbank.psbc",
                    "cn.com.spdb.mobilebank.per",
                    "com.cib.cibmb",
                    "cn.com.cmbc.newmbank",
                    "com.cebbank.mobile.cemb",
                    "com.pingan.paces.ccms"
            )));
        }
        if (!editor.putBoolean(marker, true).commit()) {
            Log.w("DroidPod", "Could not persist protected app migration");
        }
    }
}
