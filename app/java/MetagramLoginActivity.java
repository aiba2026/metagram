package org.telegram.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.MetagramApi;
import org.telegram.messenger.MetagramShim;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;

import java.util.ArrayList;

/** Metagram login screen: username + password (the account is created automatically on first login). */
public class MetagramLoginActivity extends BaseFragment {

    private EditText userEdit;
    private EditText passEdit;
    private TextView errorView;
    private TextView button;
    private boolean busy;

    public MetagramLoginActivity() {
        super();
    }

    public MetagramLoginActivity(int account) {
        super();
    }

    @Override
    public View createView(Context context) {
        actionBar.setAddToContainer(false);

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        fragmentView = root;

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        root.addView(scroll, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout col = new LinearLayout(context);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(AndroidUtilities.dp(28), AndroidUtilities.dp(72), AndroidUtilities.dp(28), AndroidUtilities.dp(28));
        scroll.addView(col, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ImageView logo = new ImageView(context);
        logo.setImageResource(R.mipmap.ic_launcher);
        col.addView(logo, new LinearLayout.LayoutParams(AndroidUtilities.dp(110), AndroidUtilities.dp(110)));

        TextView title = new TextView(context);
        title.setText("متاگرام");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = AndroidUtilities.dp(16);
        col.addView(title, tlp);

        TextView sub = new TextView(context);
        sub.setText("نام کاربری و رمز عبور خود را وارد کنید.\nاگر حساب نداشته باشید، خودکار ساخته می‌شود.");
        sub.setTextSize(14);
        sub.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        sub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = AndroidUtilities.dp(8);
        slp.bottomMargin = AndroidUtilities.dp(28);
        col.addView(sub, slp);

        userEdit = makeEdit(context, "نام کاربری (انگلیسی)", false);
        col.addView(userEdit, editParams());
        passEdit = makeEdit(context, "رمز عبور", true);
        col.addView(passEdit, editParams());

        errorView = new TextView(context);
        errorView.setTextSize(14);
        errorView.setTextColor(0xFFD32F2F);
        errorView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.topMargin = AndroidUtilities.dp(12);
        col.addView(errorView, elp);

        button = new TextView(context);
        button.setText("ورود / ساخت حساب");
        button.setTextSize(16);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(Color.WHITE);
        button.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(AndroidUtilities.dp(12));
        bg.setColor(0xFF7C3AED);
        button.setBackground(bg);
        button.setOnClickListener(v -> submit());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(50));
        blp.topMargin = AndroidUtilities.dp(18);
        col.addView(button, blp);

        return fragmentView;
    }

    @Override
    public boolean isSwipeBackEnabled(MotionEvent event) {
        return false;
    }

    private LinearLayout.LayoutParams editParams() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(50));
        p.topMargin = AndroidUtilities.dp(10);
        return p;
    }

    private EditText makeEdit(Context context, String hint, boolean password) {
        EditText e = new EditText(context);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setTextSize(16);
        e.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        e.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        e.setPadding(AndroidUtilities.dp(14), 0, AndroidUtilities.dp(14), 0);
        e.setInputType(password
                ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
                : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(AndroidUtilities.dp(12));
        bg.setStroke(AndroidUtilities.dp(1), Theme.getColor(Theme.key_divider));
        bg.setColor(Color.TRANSPARENT);
        e.setBackground(bg);
        return e;
    }

    private void submit() {
        if (busy) {
            return;
        }
        final String username = userEdit.getText().toString().trim();
        final String password = passEdit.getText().toString();
        errorView.setText("");
        if (!username.matches("[A-Za-z0-9_]{3,20}")) {
            errorView.setText("نام کاربری باید ۳ تا ۲۰ حرف انگلیسی، عدد یا _ باشد.");
            return;
        }
        if (password.length() < 4) {
            errorView.setText("رمز عبور باید حداقل ۴ کاراکتر باشد.");
            return;
        }
        busy = true;
        button.setText("لطفاً صبر کنید...");
        new Thread(() -> {
            try {
                JSONObject b = new JSONObject();
                b.put("op", "auth");
                b.put("username", username);
                b.put("password", password);
                JSONObject r = MetagramApi.call(b);
                final String token = r.getString("token");
                final JSONObject me = r.getJSONObject("me");
                AndroidUtilities.runOnUIThread(() -> onSuccess(token, me.optLong("id"), me.optString("username")));
            } catch (MetagramApi.ApiException e) {
                AndroidUtilities.runOnUIThread(() -> fail(messageFor(e.code)));
            } catch (Throwable e) {
                FileLog.e(e);
                AndroidUtilities.runOnUIThread(() -> fail("اتصال به سرور برقرار نشد. اینترنت یا فیلترشکن را بررسی کنید."));
            }
        }).start();
    }

    private static String messageFor(String code) {
        switch (code) {
            case "BAD_USERNAME":
                return "نام کاربری معتبر نیست.";
            case "BAD_PASSWORD":
                return "رمز عبور معتبر نیست.";
            case "WRONG_PASSWORD":
                return "رمز عبور اشتباه است.";
            case "FULL":
                return "ظرفیت ساخت حساب جدید پر شده است.";
            default:
                return "خطای سرور: " + code;
        }
    }

    private void fail(String text) {
        busy = false;
        button.setText("ورود / ساخت حساب");
        errorView.setText(text);
    }

    private void onSuccess(String token, long id, String username) {
        TLRPC.User user = MetagramShim.mkUser(id, username, true);
        MetagramShim.saveSession(token, id, username);
        int acc = currentAccount;
        MessagesController.getInstance(acc).cleanup();
        ConnectionsManager.getInstance(acc).setUserId(user.id);
        UserConfig.getInstance(acc).clearConfig();
        MessagesController.getInstance(acc).cleanup();
        UserConfig.getInstance(acc).syncContacts = false;
        UserConfig.getInstance(acc).setCurrentUser(user);
        UserConfig.getInstance(acc).saveConfig(true);
        MessagesStorage.getInstance(acc).cleanup(true);
        ArrayList<TLRPC.User> users = new ArrayList<>();
        users.add(user);
        MessagesStorage.getInstance(acc).putUsersAndChats(users, null, true, true);
        MessagesController.getInstance(acc).putUser(user, false);
        MetagramShim.resumePolling(acc);
        Bundle args = new Bundle();
        args.putBoolean("afterSignup", false);
        MainTabsActivity tabs = new MainTabsActivity();
        tabs.prepareDialogsActivity(args);
        presentFragment(tabs, true);
        NotificationCenter.getInstance(acc).postNotificationName(NotificationCenter.mainUserInfoChanged);
    }
}
