package org.telegram.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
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

/**
 * Metagram login in the Telegram style: email -> 6 digit code (sent by email) -> name (first time only).
 * One screen that swaps its fields, so the layout, colours and fonts follow the active Telegram theme.
 */
public class MetagramLoginActivity extends BaseFragment {

    private static final int STEP_EMAIL = 0;
    private static final int STEP_CODE = 1;
    private static final int STEP_NAME = 2;

    private interface OnOk {
        void run(JSONObject r);
    }

    private interface OnFail {
        void run(String code);
    }

    private int step = STEP_EMAIL;
    private String email = "";
    private String code = "";
    private boolean busy;
    private int resendLeft;
    private boolean destroyed;

    private TextView titleView;
    private TextView subView;
    private LinearLayout form;
    private TextView errorView;
    private TextView button;
    private TextView linkView;
    private TextView link2View;
    private EditText emailEdit;
    private EditText codeEdit;
    private EditText firstEdit;
    private EditText lastEdit;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (destroyed) {
                return;
            }
            if (resendLeft > 0) {
                resendLeft--;
            }
            refreshLinks();
            if (resendLeft > 0) {
                AndroidUtilities.runOnUIThread(this, 1000);
            }
        }
    };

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
        col.setPadding(AndroidUtilities.dp(28), AndroidUtilities.dp(64), AndroidUtilities.dp(28), AndroidUtilities.dp(28));
        scroll.addView(col, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ImageView logo = new ImageView(context);
        logo.setImageResource(R.drawable.metagram_logo);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        col.addView(logo, new LinearLayout.LayoutParams(AndroidUtilities.dp(230), AndroidUtilities.dp(60)));

        titleView = new TextView(context);
        titleView.setTextSize(22);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        titleView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = AndroidUtilities.dp(36);
        col.addView(titleView, tlp);

        subView = new TextView(context);
        subView.setTextSize(15);
        subView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        subView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = AndroidUtilities.dp(10);
        slp.bottomMargin = AndroidUtilities.dp(24);
        col.addView(subView, slp);

        form = new LinearLayout(context);
        form.setOrientation(LinearLayout.VERTICAL);
        col.addView(form, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        emailEdit = makeEdit(context, "name@example.com", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        emailEdit.setTextDirection(View.TEXT_DIRECTION_LTR);
        emailEdit.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);

        codeEdit = makeEdit(context, "------", InputType.TYPE_CLASS_NUMBER);
        codeEdit.setTextDirection(View.TEXT_DIRECTION_LTR);
        codeEdit.setGravity(Gravity.CENTER);
        codeEdit.setTextSize(26);
        codeEdit.setLetterSpacing(0.35f);
        codeEdit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        codeEdit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (step == STEP_CODE && digits(s.toString()).length() == 6) {
                    submit();
                }
            }
        });

        firstEdit = makeEdit(context, "نام", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        lastEdit = makeEdit(context, "نام خانوادگی (اختیاری)", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);

        errorView = new TextView(context);
        errorView.setTextSize(14);
        errorView.setTextColor(0xFFD32F2F);
        errorView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.topMargin = AndroidUtilities.dp(14);
        col.addView(errorView, elp);

        button = new TextView(context);
        button.setTextSize(16);
        button.setTypeface(AndroidUtilities.bold());
        button.setTextColor(Color.WHITE);
        button.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(AndroidUtilities.dp(26));
        bg.setColor(Theme.getColor(Theme.key_featuredStickers_addButton));
        button.setBackground(bg);
        button.setOnClickListener(v -> submit());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(52));
        blp.topMargin = AndroidUtilities.dp(18);
        col.addView(button, blp);

        linkView = makeLink(context);
        linkView.setOnClickListener(v -> onLinkClick());
        col.addView(linkView, linkParams());
        link2View = makeLink(context);
        link2View.setOnClickListener(v -> goBackOneStep());
        col.addView(link2View, linkParams());

        showStep(STEP_EMAIL);
        return fragmentView;
    }

    @Override
    public boolean isSwipeBackEnabled(MotionEvent event) {
        return false;
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (step != STEP_EMAIL) {
            if (invoked) {
                goBackOneStep();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        AndroidUtilities.cancelRunOnUIThread(tick);
        super.onFragmentDestroy();
    }

    // ------------------------------------------------------------------ steps

    private void showStep(int s) {
        step = s;
        errorView.setText("");
        form.removeAllViews();
        EditText focus;
        if (s == STEP_EMAIL) {
            titleView.setText("ایمیل شما");
            subView.setText("برای ورود، ایمیل خود را وارد کنید.\nیک کد تأیید برایتان ایمیل می‌شود.");
            form.addView(emailEdit, editParams());
            button.setText("ادامه");
            focus = emailEdit;
        } else if (s == STEP_CODE) {
            titleView.setText("کد را وارد کنید");
            subView.setText("کد ۶ رقمی به این ایمیل فرستاده شد:\n" + email + "\nاگر نیامد، پوشه‌ی اسپم را هم نگاه کنید.");
            codeEdit.setText("");
            form.addView(codeEdit, editParams());
            button.setText("تأیید");
            focus = codeEdit;
        } else {
            titleView.setText("اطلاعات شما");
            subView.setText("این نام به دیگران نشان داده می‌شود.");
            form.addView(firstEdit, editParams());
            form.addView(lastEdit, editParams());
            button.setText("شروع");
            focus = firstEdit;
        }
        refreshLinks();
        final EditText f = focus;
        f.requestFocus();
        AndroidUtilities.runOnUIThread(() -> {
            if (!destroyed) {
                AndroidUtilities.showKeyboard(f);
            }
        }, 250);
    }

    private void refreshLinks() {
        if (step == STEP_CODE) {
            linkView.setVisibility(View.VISIBLE);
            if (resendLeft > 0) {
                linkView.setText("ارسال دوباره‌ی کد تا " + resendLeft + " ثانیه‌ی دیگر");
                linkView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
                linkView.setEnabled(false);
            } else {
                linkView.setText("ارسال دوباره‌ی کد");
                linkView.setTextColor(Theme.getColor(Theme.key_featuredStickers_addButton));
                linkView.setEnabled(true);
            }
            link2View.setVisibility(View.VISIBLE);
            link2View.setText("ایمیل را اشتباه نوشتم");
        } else {
            linkView.setVisibility(View.GONE);
            link2View.setVisibility(step == STEP_NAME ? View.VISIBLE : View.GONE);
            link2View.setText("بازگشت");
        }
    }

    private void goBackOneStep() {
        if (busy) {
            return;
        }
        showStep(step == STEP_NAME ? STEP_CODE : STEP_EMAIL);
    }

    private void onLinkClick() {
        if (step == STEP_CODE && resendLeft <= 0) {
            sendCode(true);
        }
    }

    private void submit() {
        if (busy) {
            return;
        }
        errorView.setText("");
        if (step == STEP_EMAIL) {
            String e = emailEdit.getText().toString().trim().toLowerCase();
            if (!e.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]{2,}$")) {
                errorView.setText("ایمیل معتبر نیست.");
                return;
            }
            email = e;
            sendCode(false);
        } else if (step == STEP_CODE) {
            String c = digits(codeEdit.getText().toString());
            if (c.length() != 6) {
                errorView.setText("کد باید ۶ رقم باشد.");
                return;
            }
            code = c;
            verify("", "");
        } else {
            String first = firstEdit.getText().toString().trim();
            if (first.length() == 0) {
                errorView.setText("نام را وارد کنید.");
                return;
            }
            verify(first, lastEdit.getText().toString().trim());
        }
    }

    private void sendCode(final boolean resend) {
        setBusy(true);
        try {
            JSONObject b = new JSONObject();
            b.put("op", "code_send");
            b.put("email", email);
            call(b, r -> {
                resendLeft = r.optInt("wait", 60);
                AndroidUtilities.cancelRunOnUIThread(tick);
                AndroidUtilities.runOnUIThread(tick, 1000);
                if (step != STEP_CODE) {
                    showStep(STEP_CODE);
                } else {
                    refreshLinks();
                }
            }, c -> {
                if (resend) {
                    refreshLinks();
                }
                errorView.setText(messageFor(c));
            });
        } catch (Throwable e) {
            FileLog.e(e);
            setBusy(false);
        }
    }

    private void verify(String first, String last) {
        setBusy(true);
        try {
            JSONObject b = new JSONObject();
            b.put("op", "code_verify");
            b.put("email", email);
            b.put("code", code);
            if (first.length() > 0) {
                b.put("first_name", first);
                b.put("last_name", last);
            }
            call(b, r -> {
                if (r.optBoolean("need_signup", false)) {
                    showStep(STEP_NAME);
                    return;
                }
                try {
                    JSONObject me = r.getJSONObject("me");
                    onSuccess(r.getString("token"), me.optLong("id"), me.optString("username"), me.optString("name"));
                } catch (Throwable e) {
                    FileLog.e(e);
                    errorView.setText("پاسخ سرور درست نبود. دوباره امتحان کنید.");
                }
            }, c -> {
                errorView.setText(messageFor(c));
                if ("CODE_EXPIRED".equals(c) && step == STEP_NAME) {
                    showStep(STEP_EMAIL);
                    errorView.setText(messageFor(c));
                }
            });
        } catch (Throwable e) {
            FileLog.e(e);
            setBusy(false);
        }
    }

    private void call(final JSONObject body, final OnOk ok, final OnFail fail) {
        new Thread(() -> {
            try {
                final JSONObject r = MetagramApi.call(body);
                AndroidUtilities.runOnUIThread(() -> {
                    setBusy(false);
                    if (!destroyed) {
                        ok.run(r);
                    }
                });
            } catch (MetagramApi.ApiException e) {
                final String c = e.code;
                AndroidUtilities.runOnUIThread(() -> {
                    setBusy(false);
                    if (!destroyed) {
                        fail.run(c);
                    }
                });
            } catch (Throwable e) {
                FileLog.e(e);
                AndroidUtilities.runOnUIThread(() -> {
                    setBusy(false);
                    if (!destroyed) {
                        fail.run("NETWORK");
                    }
                });
            }
        }).start();
    }

    private void setBusy(boolean b) {
        busy = b;
        if (b) {
            button.setText("لطفاً صبر کنید...");
        } else if (step == STEP_EMAIL) {
            button.setText("ادامه");
        } else if (step == STEP_CODE) {
            button.setText("تأیید");
        } else {
            button.setText("شروع");
        }
    }

    private static String messageFor(String code) {
        switch (code) {
            case "BAD_EMAIL":
                return "ایمیل معتبر نیست.";
            case "WAIT":
                return "چند لحظه صبر کنید و دوباره کد بگیرید.";
            case "TOO_MANY_CODES":
                return "تعداد درخواست‌ها زیاد شد. یک ساعت دیگر امتحان کنید.";
            case "FULL":
                return "ظرفیت ساخت حساب جدید پر شده است.";
            case "MAIL_NOT_CONFIGURED":
                return "ارسال ایمیل روی سرور هنوز تنظیم نشده است.";
            case "MAIL_FAILED":
                return "ایمیل فرستاده نشد. کمی بعد دوباره امتحان کنید.";
            case "CODE_INVALID":
                return "کد اشتباه است.";
            case "CODE_EXPIRED":
                return "کد منقضی شده است. کد تازه بگیرید.";
            case "NETWORK":
                return "اتصال به سرور برقرار نشد. اینترنت یا فیلترشکن را بررسی کنید.";
            default:
                return "خطای سرور: " + code;
        }
    }

    // ------------------------------------------------------------------ views

    private LinearLayout.LayoutParams editParams() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(54));
        p.topMargin = AndroidUtilities.dp(10);
        return p;
    }

    private LinearLayout.LayoutParams linkParams() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = AndroidUtilities.dp(18);
        return p;
    }

    private TextView makeLink(Context context) {
        TextView t = new TextView(context);
        t.setTextSize(15);
        t.setGravity(Gravity.CENTER);
        t.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(8), AndroidUtilities.dp(12), AndroidUtilities.dp(8));
        t.setTextColor(Theme.getColor(Theme.key_featuredStickers_addButton));
        return t;
    }

    private EditText makeEdit(Context context, String hint, int inputType) {
        final EditText e = new EditText(context);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setTextSize(17);
        e.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        e.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        e.setPadding(AndroidUtilities.dp(16), 0, AndroidUtilities.dp(16), 0);
        e.setInputType(inputType | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        setFieldBackground(e, false);
        e.setOnFocusChangeListener((v, focused) -> setFieldBackground(e, focused));
        e.setOnEditorActionListener((v, actionId, event) -> {
            submit();
            return true;
        });
        return e;
    }

    private void setFieldBackground(EditText e, boolean active) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(AndroidUtilities.dp(12));
        bg.setStroke(AndroidUtilities.dp(active ? 2 : 1), Theme.getColor(active
                ? Theme.key_windowBackgroundWhiteInputFieldActivated
                : Theme.key_windowBackgroundWhiteInputField));
        bg.setColor(Color.TRANSPARENT);
        e.setBackground(bg);
    }

    /** Turns Persian/Arabic digits into 0-9 and drops everything that is not a digit. */
    private static String digits(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= '0' && ch <= '9') {
                sb.append(ch);
            } else if (ch >= '\u06F0' && ch <= '\u06F9') {
                sb.append((char) ('0' + (ch - '\u06F0')));
            } else if (ch >= '\u0660' && ch <= '\u0669') {
                sb.append((char) ('0' + (ch - '\u0660')));
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ done

    private void onSuccess(String token, long id, String username, String name) {
        TLRPC.User user = MetagramShim.mkUser(id, username, name, true);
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
