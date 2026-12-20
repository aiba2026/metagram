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
                  ("MetagramShim", "messenger"), ("MetagramLoginActivity", "ui")):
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

# 3) login screen
n = 0
for f in glob.glob(os.path.join(SRC, "ui/**/*.java"), recursive=True):
    if f.endswith("/LoginActivity.java") or f.endswith("/MetagramLoginActivity.java"):
        continue
    t = rd(f)
    t2 = re.sub(r"new LoginActivity\((availableAccount|freeAccount)\)", r"new MetagramLoginActivity(\1)", t)
    t2 = t2.replace("instanceof LoginActivity", "instanceof MetagramLoginActivity")
    if t2 != t:
        wr(f, t2)
        n += 1
print("OK login references replaced in", n, "files")

la = os.path.join(SRC, "ui/LaunchActivity.java")
s = rd(la)
span = method_span(s, "private BaseFragment getClientNotActivatedFragment()")
if not span:
    sys.exit("PATCH FAILED: getClientNotActivatedFragment")
s = s[:span[0]] + "private BaseFragment getClientNotActivatedFragment() {\n        return new MetagramLoginActivity();\n    }" + s[span[1]:]
wr(la, s)
print("OK LaunchActivity login (no intro screen)")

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
    "        return MetagramShim.brand(getStringV2Raw(key, stringRes, fallback));\n"
    "    }\n\n"
    "    @Nullable\n"
    "    private String getStringV2Raw(String key, @StringRes int stringRes, String fallback) {",
    "LocaleController brand wrapper")

# 6c) wordmark in the title of the chats screen + our drawables
replace_once(os.path.join(SRC, "ui/DialogsActivity.java"),
    "logoDrawable = context.getResources().getDrawable(R.drawable.telegram_logo_2).mutate();\n"
    "                logoDrawable.setBounds(0, dp(2), logoDrawable.getIntrinsicWidth(), dp(2) + logoDrawable.getIntrinsicHeight());",
    "logoDrawable = context.getResources().getDrawable(R.drawable.metagram_title).mutate();\n"
    "                logoDrawable.setBounds(0, dp(3), dp(130), dp(3) + dp(22));",
    "chats screen title wordmark")
for d in glob.glob(os.path.join(here, "res/drawable-nodpi")):
    dest = os.path.join(RES, "drawable-nodpi")
    os.makedirs(dest, exist_ok=True)
    for f in os.listdir(d):
        shutil.copy(os.path.join(d, f), os.path.join(dest, f))
print("OK wordmark drawables")

# 7) smaller + faster build: phones only (arm)
ab = os.path.join(tg, "TMessagesProj_App/build.gradle")
s = rd(ab)
s = s.replace('abiFilters "armeabi-v7a", "arm64-v8a", "x86", "x86_64"', 'abiFilters "armeabi-v7a", "arm64-v8a"')
wr(ab, s)
print("OK ABI filters (arm only)")
print("ALL PATCHES APPLIED")
