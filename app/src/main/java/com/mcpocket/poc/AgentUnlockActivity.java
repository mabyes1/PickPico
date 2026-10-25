package com.mcpocket.poc;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.view.WindowManager;
import android.widget.*;

/** Android owns authentication; PickPico receives only its success callback. */
public final class AgentUnlockActivity extends Activity {
    static volatile boolean ownerUiVisible;
    static final String EXTRA_REQUEST = "owner_unlock_request";
    private AgentUnlockControl control;
    private TextView message;
    private PickPicoTheme.State theme;
    private boolean request, authenticating;
    private CancellationSignal cancellation;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        if (Build.VERSION.SDK_INT >= 31) getWindow().setHideOverlayWindows(true);
        control = AgentUnlockControl.get(this); showIntent(getIntent());
    }
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent); setIntent(intent); if (!authenticating) showIntent(intent);
    }
    private void showIntent(Intent intent) {
        request = intent != null && intent.getBooleanExtra(EXTRA_REQUEST, false);
        setShowWhenLocked(request); setTurnScreenOn(request);
        if (request) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        theme = PickPicoTheme.load(this);
        getWindow().setStatusBarColor(PickPicoTheme.BASE_BG); getWindow().setNavigationBarColor(PickPicoTheme.BASE_BG);
        FrameLayout stage = new FrameLayout(this);
        stage.addView(new PickPicoTheme.BackgroundView(this, theme), new FrameLayout.LayoutParams(-1, -1));
        ScrollView scroll = new ScrollView(this); scroll.setPadding(dp(24), dp(32), dp(24), dp(24));
        SystemBarInsets.apply(scroll, true, true); stage.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout root = new LinearLayout(this); root.setOrientation(1); root.setPadding(dp(24), dp(24), dp(24), dp(24));
        root.setBackground(PickPicoTheme.card(theme, dp(24), false)); scroll.addView(root); setContentView(stage);
        label(root, "PickPico · 指紋授權", 14); label(root, "讓 Agent 接著做", 26);
        label(root, "驗證一次，工作中持續接續。關屏與更新不打斷；閒置 15 分鐘結束。", 14);
        message = label(root, "", 14);
        if (!request) {
            Switch requests = new Switch(this); requests.setText("接受 Agent 解鎖要求");
            requests.setTextColor(PickPicoTheme.text(theme)); requests.setChecked(control.requestsAllowed());
            requests.setFilterTouchesWhenObscured(true);
            requests.setOnCheckedChangeListener((v, checked) -> control.setRequestsAllowed(checked)); root.addView(requests);
        }
        if (control.active() && !control.needsAuthentication()) {
            button(root, "結束授權", () -> { control.revoke("revoked_by_owner"); finish(); }); return;
        }
        button(root, "使用指紋允許", this::authenticate);
        button(root, "取消", () -> { control.declineOwner(); finish(); });
        if (request) root.post(this::authenticate);
    }
    private void authenticate() {
        if (authenticating || !control.requestsAllowed()) return;
        if (!ExtendUnlockControl.hasPermission(this)) {
            message.setText("先開啟 PickPico 保持解鎖權限。"); return;
        }
        authenticating = true;
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        if (keyguard != null && keyguard.isDeviceLocked()) {
            keyguard.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                @Override public void onDismissSucceeded() { getWindow().getDecorView().postDelayed(() -> authenticated("system_unlock"), 250); }
                @Override public void onDismissCancelled() { cancelled("已取消驗證"); }
                @Override public void onDismissError() { cancelled("請再點一次使用指紋"); }
            });
        } else if (Build.VERSION.SDK_INT >= 28) {
            cancellation = new CancellationSignal();
            BiometricPrompt.Builder builder = new BiometricPrompt.Builder(this).setTitle("允許這次工作保持解鎖")
                    .setSubtitle("PickPico · 工作完成後結束");
            if (Build.VERSION.SDK_INT >= 30) builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            else if (Build.VERSION.SDK_INT >= 29) builder.setDeviceCredentialAllowed(true);
            else builder.setNegativeButton("取消", getMainExecutor(), (dialog, which) -> cancelled("已取消驗證"));
            builder.build().authenticate(cancellation, getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                    authenticated(Build.VERSION.SDK_INT >= 30 && result.getAuthenticationType() == BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL
                            ? "device_credential" : "biometric");
                }
                @Override public void onAuthenticationError(int code, CharSequence error) { cancelled(error.toString()); }
            });
        } else {
            Intent confirm = keyguard == null ? null : keyguard.createConfirmDeviceCredentialIntent("允許這次工作保持解鎖", "由 Android 驗證");
            if (confirm != null) startActivityForResult(confirm, 1); else cancelled("尚未設定系統解鎖");
        }
    }
    void authenticated(String method) {
        try { control.acceptOwnerAuthentication(method); finish(); }
        catch (RuntimeException error) { cancelled(error.getMessage()); }
    }
    private void cancelled(String reason) { authenticating = false; control.declineOwner(); message.setText(reason); }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 1) { if (resultCode == RESULT_OK) authenticated("device_credential"); else cancelled("已取消驗證"); }
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private TextView label(LinearLayout root, String text, int size) {
        TextView view = new TextView(this); view.setText(text); view.setTextSize(size);
        view.setTextColor(size > 20 ? PickPicoTheme.text(theme) : PickPicoTheme.muted(theme));
        view.setPadding(0, 0, 0, dp(16)); root.addView(view); return view;
    }
    private void button(LinearLayout root, String text, Runnable action) {
        Button button = new Button(this); button.setText(text); button.setFilterTouchesWhenObscured(true); button.setAllCaps(false);
        button.setTextColor(PickPicoTheme.text(theme)); button.setBackground(PickPicoTheme.control(theme, dp(14), PickPicoTheme.GREEN, text.startsWith("使用")));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, dp(52)); size.topMargin = dp(12);
        button.setOnClickListener(v -> action.run()); root.addView(button, size);
    }
    @Override public void onBackPressed() { control.declineOwner(); super.onBackPressed(); }
    @Override protected void onResume() { super.onResume(); ownerUiVisible = true; }
    @Override protected void onPause() { ownerUiVisible = false; super.onPause(); }
    @Override protected void onDestroy() { if (cancellation != null) cancellation.cancel(); super.onDestroy(); }
}
