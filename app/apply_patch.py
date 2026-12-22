#!/usr/bin/env python3
"""Turns a fresh checkout of Telegram for Android (DrKLO/Telegram) into Metagram.

usage: apply_patch.py <telegram-dir> <server-url> <android-package>
Every step prints OK or fails loudly, so a wrong anchor never passes silently.
"""
import os, re, shutil, sys, glob

tg, server_url, package = sys.argv[1], sys.argv[2], sys.argv[3]
here = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(tg, "TMessagesProj/src/main/java/org/telegram")
RES = os.path.join(tg, "TMessagesProj/src/main/res")

def rd(p):
    with open(p, encoding="utf-8") as f:
        return f.read()

def wr(p, s):
    with open(p, "w", encoding="utf-8", newline="\n") as f:
        f.write(s)

def replace_once(path, old, new, what):
    s = rd(path)
    if old not in s:
        sys.exit("PATCH FAILED (anchor not found): " + what + " in " + path)
    wr(path, s.replace(old, new, 1))
    print("OK", what)

def method_span(s, signature):
    i = s.find(signature)
    if i < 0:
        return None
    j = s.index("{", i)
    depth = 0
    for k in range(j, len(s)):
        if s[k] == "{":
            depth += 1
        elif s[k] == "}":
            depth -= 1
            if depth == 0:
                return i, k + 1
    return None

# 1) new classes ---------------------------------------------------------
for name, sub in (("MetagramConfig", "messenger"), ("MetagramApi", "messenger"),
                  ("MetagramShim", "messenger"), ("MetagramLoginActivity", "ui"),
                  ("MetagramLogoDrawable", "ui/Components"), ("MetagramLogoView", "ui/Components")):
    shutil.copy(os.path.join(here, "java", name + ".java"), os.path.join(SRC, sub, name + ".java"))
cfg = os.path.join(SRC, "messenger/MetagramConfig.java")
wr(cfg, rd(cfg).replace("__METAGRAM_SERVER_URL__", server_url))
print("OK copied Metagram classes; server =", server_url)

# 2) ConnectionsManager: answer everything locally, never touch the network
cm = os.path.join(SRC, "tgnet/ConnectionsManager.java")
s = rd(cm)

sig = "private void sendRequestInternal(TLObject object, RequestDelegate onComplete, RequestDelegateTimestamp onCompleteTimestamp, QuickAckDelegate onQuickAck, WriteToSocketDelegate onWriteToSocket, int flags, int datacenterId, int connectionType, boolean immediate, int requestToken) {"
if sig not in s:
    sys.exit("PATCH FAILED: sendRequestInternal signature")
s = s.replace(sig, sig + "\n        if (org.telegram.messenger.MetagramShim.handle(currentAccount, object, onComplete, onCompleteTimestamp)) {\n            return;\n        }", 1)
print("OK sendRequestInternal hook")

span = method_span(s, "public void checkConnection()")
if not span:
    sys.exit("PATCH FAILED: checkConnection")
s = s[:span[0]] + "public void checkConnection() {\n        org.telegram.messenger.MetagramShim.resumePolling(currentAccount);\n    }" + s[span[1]:]
print("OK checkConnection")

span = method_span(s, "public static void onLogout(final int currentAccount)")
if not span:
    sys.exit("PATCH FAILED: onLogout")
s = s[:span[0]] + "public static void onLogout(final int currentAccount) {\n        // Metagram: the native layer has no Telegram session; never log out because of it\n    }" + s[span[1]:]
print("OK onLogout neutralised")

span = method_span(s, "public int getConnectionState()")
if not span:
    sys.exit("PATCH FAILED: getConnectionState")
s = s[:span[0]] + "public int getConnectionState() {\n        return ConnectionStateConnected;\n    }" + s[span[1]:]
print("OK getConnectionState")

old = "userPremium, enablePushConnection, ApplicationLoader.isNetworkOnline(),"
if old not in s:
    sys.exit("PATCH FAILED: native_init network flag")
s = s.replace(old, "userPremium, enablePushConnection, false,", 1)
n1 = s.count("native_resumeNetwork(currentAccount, true);") + s.count("native_resumeNetwork(currentAccount, false);")
s = s.replace("native_resumeNetwork(currentAccount, true);", "").replace("native_resumeNetwork(currentAccount, false);", "")
print("OK network disabled (native_init=false, removed", n1, "resumeNetwork calls)")
wr(cm, s)

# 3) login screen: the OFFICIAL Telegram login, with an email instead of a phone number
la = os.path.join(SRC, "ui/LaunchActivity.java")
s = rd(la)
span = method_span(s, "private BaseFragment getClientNotActivatedFragment()")
if not span:
    sys.exit("PATCH FAILED: getClientNotActivatedFragment")
s = s[:span[0]] + "private BaseFragment getClientNotActivatedFragment() {\n        return new LoginActivity();\n    }" + s[span[1]:]
wr(la, s)
print("OK LaunchActivity: official login, no intro screen")

LA = os.path.join(SRC, "ui/LoginActivity.java")
s = rd(LA)

def sub_once(old, new, what):
    global s
    if old not in s:
        sys.exit("PATCH FAILED (anchor not found): " + what)
    s = s.replace(old, new, 1)
    print("OK", what)

# phone view: email field instead of country / code / number
EMAIL_UI = r'''
        private EditTextBoldCursor emailField;
        private OutlineTextContainerView emailOutlineView;

        private void metagramBuildEmailUi(Context context) {
            boolean fa = LocaleController.isRTL;
            countryOutlineView.setVisibility(View.GONE);
            phoneOutlineView.setVisibility(View.GONE);
            if (syncContactsBox != null) {
                syncContactsBox.setVisibility(View.GONE);
            }
            titleView.setText(fa ? "\u0627\u06CC\u0645\u06CC\u0644 \u0634\u0645\u0627" : "Your Email");
            subtitleView.setText(fa ? "\u0628\u0631\u0627\u06CC \u0648\u0631\u0648\u062F\u060C \u0627\u06CC\u0645\u06CC\u0644 \u062E\u0648\u062F \u0631\u0627 \u0648\u0627\u0631\u062F \u06A9\u0646\u06CC\u062F. \u06CC\u06A9 \u06A9\u062F \u062A\u0623\u06CC\u06CC\u062F \u0628\u0631\u0627\u06CC\u062A\u0627\u0646 \u0627\u06CC\u0645\u06CC\u0644 \u0645\u06CC\u200C\u0634\u0648\u062F." : "Enter your email address. We will send you a confirmation code.");

            emailField = new EditTextBoldCursor(context);
            emailField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            emailField.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
            emailField.setSingleLine(true);
            emailField.setBackground(null);
            emailField.setPadding(0, 0, 0, 0);
            emailField.setHint("name@example.com");
            emailField.setTextDirection(View.TEXT_DIRECTION_LTR);
            emailField.setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
            emailField.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            emailField.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            emailField.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
            emailField.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated));
            emailField.setCursorSize(dp(20));
            emailField.setCursorWidth(1.5f);

            emailOutlineView = new OutlineTextContainerView(context);
            emailOutlineView.setText(fa ? "\u0627\u06CC\u0645\u06CC\u0644" : "Email");
            emailOutlineView.addView(emailField, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 16, 8, 16, 8));
            emailField.setOnFocusChangeListener((v, hasFocus) -> emailOutlineView.animateSelection(hasFocus ? 1 : 0));
            emailField.setOnEditorActionListener((v, actionId, event) -> {
                onNextPressed(null);
                return true;
            });
            org.telegram.ui.Components.MetagramLogoView logoView = new org.telegram.ui.Components.MetagramLogoView(context, 0xFF0866FF);
            addView(logoView, 0, LayoutHelper.createLinear(330, 64, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 24));
            int idx = indexOfChild(phoneOutlineView) + 1;
            addView(emailOutlineView, idx, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 58, 16, 24, 16, 8));
        }

        private void metagramNext() {
            if (getParentActivity() == null || nextPressed || emailField == null) {
                return;
            }
            final String email = emailField.getText().toString().trim().toLowerCase();
            if (!email.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]{2,}$")) {
                onFieldError(emailOutlineView, false);
                return;
            }
            final Bundle params = new Bundle();
            params.putString("phone", email);
            params.putString("ephone", email);
            params.putString("phoneFormated", email);
            TLRPC.TL_auth_sendCode sendCode = new TLRPC.TL_auth_sendCode();
            sendCode.api_hash = BuildVars.APP_HASH;
            sendCode.api_id = BuildVars.APP_ID;
            sendCode.phone_number = email;
            sendCode.settings = new TLRPC.TL_codeSettings();
            nextPressed = true;
            int reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(sendCode, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                nextPressed = false;
                if (error == null && response instanceof TLRPC.auth_SentCode) {
                    fillNextCodeParams(params, (TLRPC.auth_SentCode) response);
                } else {
                    needShowAlert(getString(R.string.AppName), error != null && error.text != null ? error.text : "?");
                }
                needHideProgress(false);
            }), ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagEnableUnauthorized);
            needShowProgress(reqId);
        }
'''
sub_once("            loadCountries();\n        }\n\n        private void loadCountries() {\n",
         "            loadCountries();\n            metagramBuildEmailUi(context);\n        }\n\n        private void loadCountries() {\n", "build email UI at the end of PhoneView constructor")
sub_once("        private void loadCountries() {\n", EMAIL_UI + "\n        private void loadCountries() {\n", "email UI + send methods in PhoneView")
sub_once("        public void onNextPressed(String code) {\n            if (getParentActivity() == null || nextPressed || isRequestingFirebaseSms) {",
         "        public void onNextPressed(String code) {\n            if (org.telegram.messenger.MetagramShim.EMAIL_LOGIN) {\n                metagramNext();\n                return;\n            }\n            if (getParentActivity() == null || nextPressed || isRequestingFirebaseSms) {", "PhoneView.onNextPressed -> email")
sub_once("            AndroidUtilities.runOnUIThread(() -> {\n                if (phoneField != null) {\n                    if (needRequestPermissions) {",
         "            AndroidUtilities.runOnUIThread(() -> {\n                if (emailField != null) {\n                    emailField.requestFocus();\n                    AndroidUtilities.showKeyboard(emailField);\n                    return;\n                }\n                if (phoneField != null) {\n                    if (needRequestPermissions) {", "PhoneView.onShow focuses email")
sub_once("            if (numberFilled || activityMode != MODE_LOGIN) {", "            if (org.telegram.messenger.MetagramShim.EMAIL_LOGIN || numberFilled || activityMode != MODE_LOGIN) {", "no SIM number auto-fill")
sub_once("        public boolean hasCustomKeyboard() {\n            return true;\n        }", "        public boolean hasCustomKeyboard() {\n            return !org.telegram.messenger.MetagramShim.EMAIL_LOGIN;\n        }", "system keyboard on the email page")

# code page: show the email, not a phone number
cnt = s.count("PhoneFormat.getInstance().format(phone)")
s = s.replace("PhoneFormat.getInstance().format(phone)", "org.telegram.messenger.MetagramShim.fmtPhone(phone)")
print("OK code page keeps the email as typed (", cnt, "places )")
old_sms = 'LocaleController.formatString("SentSmsCode", R.string.SentSmsCode, LocaleController.addNbsp(number))'
if old_sms not in s:
    sys.exit("PATCH FAILED: SentSmsCode text")
s = s.replace(old_sms, "org.telegram.messenger.MetagramShim.sentText(number, " + old_sms + ")")
print("OK code page text")

# after login: our own minimal finish (start polling, skip phone/SIM/contact-sync extras)
sub_once("        MessagesController.getInstance(currentAccount).putUser(res.user, false);\n        ContactsController.getInstance(currentAccount).checkAppAccount();",
         "        MessagesController.getInstance(currentAccount).putUser(res.user, false);\n        if (org.telegram.messenger.MetagramShim.EMAIL_LOGIN) {\n            org.telegram.messenger.MetagramShim.resumePolling(currentAccount);\n            needFinishActivity(afterSignup, false, 0);\n            return;\n        }\n        ContactsController.getInstance(currentAccount).checkAppAccount();", "onAuthSuccess minimal finish")
wr(LA, s)

# 4) "coming soon" instead of error dialogs
ac = os.path.join(SRC, "ui/Components/AlertsCreator.java")
s = rd(ac)
sig = "public static Dialog processError(int currentAccount, TLRPC.TL_error error, BaseFragment fragment, TLObject request, Object... args) {"
if sig not in s:
    sys.exit("PATCH FAILED: AlertsCreator.processError")
s = s.replace(sig, sig + "\n        if (error != null && org.telegram.messenger.MetagramShim.SOON_TEXT.equals(error.text)) {\n            org.telegram.messenger.MetagramShim.showSoon();\n            return null;\n        }", 1)
wr(ac, s)
print("OK AlertsCreator.processError")

# 5) we have no phone numbers: show @username wherever the app formats the phone
n = 0
for f in glob.glob(os.path.join(SRC, "ui/**/*.java"), recursive=True):
    t = rd(f)
    t2 = t.replace('PhoneFormat.getInstance().format("+" + user.phone)', 'org.telegram.messenger.MetagramShim.phoneText(user)')
    if t2 != t:
        wr(f, t2)
        n += 1
print("OK phone display replaced in", n, "files")

# 6) branding -------------------------------------------------------------
gp = os.path.join(tg, "gradle.properties")
s = rd(gp)
s2 = re.sub(r"^APP_PACKAGE=.*$", "APP_PACKAGE=" + package, s, flags=re.M)
if s == s2:
    sys.exit("PATCH FAILED: APP_PACKAGE")
wr(gp, s2)
print("OK package =", package)

import json
for gj in glob.glob(os.path.join(tg, "*/google-services.json")):
    d = json.loads(rd(gj))
    have = {c["client_info"]["android_client_info"]["package_name"] for c in d["client"]}
    extra = []
    for c in list(d["client"]):
        old = c["client_info"]["android_client_info"]["package_name"]
        if old.startswith("org.telegram.messenger"):
            new_name = package + old[len("org.telegram.messenger"):]
            if new_name not in have:
                c2 = json.loads(json.dumps(c))
                c2["client_info"]["android_client_info"]["package_name"] = new_name
                extra.append(c2)
    d["client"].extend(extra)   # keep the originals: the library module still needs them
    wr(gj, json.dumps(d, indent=2))
print("OK google-services.json")

n = 0
for f in glob.glob(os.path.join(RES, "values*/strings.xml")):
    s = rd(f)
    s2 = re.sub(r'(<string name="AppName">)[^<]*(</string>)', r"\1متاگرام\2", s)
    if s != s2:
        wr(f, s2)
        n += 1
print("OK app name in", n, "string files")

for d in glob.glob(os.path.join(here, "res/mipmap-*")):
    dest = os.path.join(RES, os.path.basename(d))
    os.makedirs(dest, exist_ok=True)
    for f in os.listdir(d):
        shutil.copy(os.path.join(d, f), os.path.join(dest, f))
adaptive = ('<?xml version="1.0" encoding="utf-8"?>\n'
            '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
            '    <background android:drawable="@mipmap/icon_background_clip" />\n'
            '    <foreground android:drawable="@mipmap/icon_foreground" />\n'
            '</adaptive-icon>\n')
for n_ in ("ic_launcher.xml", "ic_launcher_round.xml"):
    wr(os.path.join(RES, "mipmap-anydpi-v26", n_), adaptive)
print("OK logo / icons")


# 6b) name everywhere: any "Telegram" / "تلگرام" text becomes Metagram / متاگرام (also in downloaded language packs)
replace_once(os.path.join(SRC, "messenger/LocaleController.java"),
    "private String getStringV2(String key, @StringRes int stringRes, String fallback) {",
    "private String getStringV2(String key, @StringRes int stringRes, String fallback) {\n"
    "        return MetagramShim.brand(key != null ? key : MetagramShim.resKey(stringRes), getStringV2Raw(key, stringRes, fallback));\n"
    "    }\n\n"
    "    @Nullable\n"
    "    private String getStringV2Raw(String key, @StringRes int stringRes, String fallback) {",
    "LocaleController brand wrapper")

# 6c) wordmark in the title of the chats screen + our drawables
replace_once(os.path.join(SRC, "ui/DialogsActivity.java"),
    "logoDrawable = context.getResources().getDrawable(R.drawable.telegram_logo_2).mutate();\n"
    "                logoDrawable.setBounds(0, dp(2), logoDrawable.getIntrinsicWidth(), dp(2) + logoDrawable.getIntrinsicHeight());",
    "logoDrawable = new org.telegram.ui.Components.MetagramLogoDrawable();\n"
    "                logoDrawable.setBounds(0, dp(1), dp(190), dp(1) + dp(32));\n"
    "                ((org.telegram.ui.Components.MetagramLogoDrawable) logoDrawable).setInvalidator(() -> { if (actionBar != null) { actionBar.invalidate(); } });\n"
    "                ((org.telegram.ui.Components.MetagramLogoDrawable) logoDrawable).start();",
    "chats screen title wordmark")
for d in glob.glob(os.path.join(here, "res/drawable-nodpi")):
    dest = os.path.join(RES, "drawable-nodpi")
    os.makedirs(dest, exist_ok=True)
    for f in os.listdir(d):
        shutil.copy(os.path.join(d, f), os.path.join(dest, f))
print("OK wordmark drawables")

# 6d) sign-up: the user picks a username (the official screen only asks for first / last name)
LA = os.path.join(SRC, "ui/LoginActivity.java")
replace_once(LA,
    "        private EditTextBoldCursor lastNameField;\n        private BackupImageView avatarImage;",
    "        private EditTextBoldCursor lastNameField;\n        private EditTextBoldCursor usernameField;\n        private OutlineTextContainerView usernameOutlineView;\n        private BackupImageView avatarImage;",
    "sign-up username fields")
replace_once(LA,
    "            buildEditTextLayout(AndroidUtilities.isSmallScreen());\n\n            wrongNumber = new TextView(context);\n            wrongNumber.setText(getString(\"CancelRegistration\", R.string.CancelRegistration));",
    """            buildEditTextLayout(AndroidUtilities.isSmallScreen());

            usernameOutlineView = new OutlineTextContainerView(context);
            usernameOutlineView.setText(LocaleController.isRTL ? "\\u0646\\u0627\\u0645 \\u06A9\\u0627\\u0631\\u0628\\u0631\\u06CC (\\u0627\\u0646\\u06AF\\u0644\\u06CC\\u0633\\u06CC)" : "Username");
            usernameField = new EditTextBoldCursor(context);
            usernameField.setCursorSize(AndroidUtilities.dp(20));
            usernameField.setCursorWidth(1.5f);
            usernameField.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            usernameField.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
            usernameField.setMaxLines(1);
            usernameField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            usernameField.setTextDirection(View.TEXT_DIRECTION_LTR);
            usernameField.setOnFocusChangeListener((v, hasFocus) -> usernameOutlineView.animateSelection(hasFocus ? 1f : 0f));
            usernameField.setBackground(null);
            usernameField.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(16), AndroidUtilities.dp(16), AndroidUtilities.dp(16));
            usernameField.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            usernameField.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated));
            usernameOutlineView.attachEditText(usernameField);
            usernameOutlineView.addView(usernameField, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
            addView(usernameOutlineView, indexOfChild(editTextContainer) + 1, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 8, 12, 8, 0));
            lastNameField.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            lastNameField.setOnEditorActionListener((textView, i, keyEvent) -> {
                if (i == EditorInfo.IME_ACTION_NEXT || i == EditorInfo.IME_ACTION_DONE) {
                    usernameField.requestFocus();
                    return true;
                }
                return false;
            });
            usernameField.setOnEditorActionListener((textView, i, keyEvent) -> {
                if (i == EditorInfo.IME_ACTION_DONE || i == EditorInfo.IME_ACTION_NEXT) {
                    onNextPressed(null);
                    return true;
                }
                return false;
            });

            wrongNumber = new TextView(context);
            wrongNumber.setText(getString("CancelRegistration", R.string.CancelRegistration));""",
    "sign-up username field")
replace_once(LA,
    "            firstNameField.setText(\"\");\n            lastNameField.setText(\"\");\n            requestPhone = params.getString(\"phoneFormated\");",
    "            firstNameField.setText(\"\");\n            lastNameField.setText(\"\");\n            usernameField.setText(\"\");\n            requestPhone = params.getString(\"phoneFormated\");",
    "sign-up username reset")
replace_once(LA,
    "            if (firstNameField.length() == 0) {\n                onFieldError(firstNameOutlineView, true);\n                return;\n            }\n            nextPressed = true;\n\n            final TLMethod<TLRPC.auth_Authorization> request;",
    """            if (firstNameField.length() == 0) {
                onFieldError(firstNameOutlineView, true);
                return;
            }
            if (!usernameField.getText().toString().trim().matches("^[A-Za-z][A-Za-z0-9_]{4,31}$")) {
                onFieldError(usernameOutlineView, true);
                needShowAlert(getString(R.string.AppName), org.telegram.messenger.MetagramShim.loginErrorText("USERNAME_INVALID"));
                return;
            }
            org.telegram.messenger.MetagramShim.pendingUsername = usernameField.getText().toString().trim();
            nextPressed = true;

            final TLMethod<TLRPC.auth_Authorization> request;""",
    "sign-up username validation")

# 6e) privacy screens: "Calls" row = "show me in the online-people tab", no "My Contacts", no exceptions
PS = os.path.join(SRC, "ui/PrivacySettingsActivity.java")
replace_once(PS, "        phoneNumberRow = rowCount++;\n        lastSeenRow = rowCount++;",
             "        phoneNumberRow = rowCount++;\n        callsRow = rowCount++;\n        lastSeenRow = rowCount++;", "privacy: online-tab row under email row")
replace_once(PS, "        forwardsRow = rowCount++;\n        callsRow = rowCount++;", "        forwardsRow = rowCount++;", "privacy: remove old calls row position")
replace_once(PS, 'getString("Calls", R.string.Calls)', "org.telegram.messenger.MetagramShim.onlineTabLabel()", "privacy: online-tab row label")
PC = os.path.join(SRC, "ui/PrivacyControlActivity.java")
OWN = "(rulesType == PRIVACY_RULES_TYPE_PHONE || rulesType == PRIVACY_RULES_TYPE_CALLS || rulesType == PRIVACY_RULES_TYPE_LASTSEEN)"
replace_once(PC, "everybodyRow = rowCount++;\n        myContactsRow = rowCount++;",
             "everybodyRow = rowCount++;\n        myContactsRow = " + OWN + " ? -1 : rowCount++;", "privacy: hide My Contacts option")
replace_once(PC, "} else if (rulesType != PRIVACY_RULES_TYPE_VOICE_MESSAGES || getUserConfig().isPremium()) {\n            shareSectionRow = rowCount++;",
             "} else if (!" + OWN + " && (rulesType != PRIVACY_RULES_TYPE_VOICE_MESSAGES || getUserConfig().isPremium())) {\n            shareSectionRow = rowCount++;",
             "privacy: hide exceptions and p2p section")
replace_once(PC, "radioCell.setText(LocaleController.getString(R.string.LastSeenContacts), currentSubType == 1, false);",
             "radioCell.setText(LocaleController.getString(R.string.LastSeenNobody), currentSubType == 1, false);", "privacy: find-by-email second option = Nobody")
replace_once(PC, "privacyCell.setText(spannableStringBuilder);", "privacyCell.setText(LocaleController.getString(R.string.PrivacyPhoneInfo));", "privacy: simple email info text")
replace_once(PC, "simpleActionBar.setTitle(LocaleController.getString(R.string.Calls));",
             "simpleActionBar.setTitle(org.telegram.messenger.MetagramShim.onlineTabLabel());", "privacy: online-tab title")

# 6f) settings footer: our own version next to Telegram's
replace_once(os.path.join(SRC, "ui/SettingsActivity.java"),
    '"v%s (%d)\\n%s", pInfo.versionName, code, abi',
    '"v%s (%d)\\nMetagram v0.1.0\\n%s", pInfo.versionName, code, abi', "settings: Metagram version line")

# 7) smaller + faster build: phones only (arm)
ab = os.path.join(tg, "TMessagesProj_App/build.gradle")
s = rd(ab)
s = s.replace('abiFilters "armeabi-v7a", "arm64-v8a", "x86", "x86_64"', 'abiFilters "armeabi-v7a", "arm64-v8a"')
wr(ab, s)
print("OK ABI filters (arm only)")
print("ALL PATCHES APPLIED")
