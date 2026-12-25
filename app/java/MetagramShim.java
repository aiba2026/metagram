package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.widget.Toast;
import org.telegram.tgnet.NativeByteBuffer;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.RequestDelegateTimestamp;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.regex.Pattern;

/**
 * Metagram "translator": intercepts Telegram TL requests (ConnectionsManager.sendRequestInternal)
 * and answers them from the Metagram Cloudflare server instead of Telegram's servers.
 * Everything that is not implemented answers with the error COMING_SOON.
 */
public class MetagramShim {
    /** typing / read / status calls get their own thread so a slow request on globalQueue never delays them */
    private static final java.util.concurrent.ExecutorService FAST = java.util.concurrent.Executors.newSingleThreadExecutor();
    /** photo uploads / downloads and AI calls can be slow; they must not hold up the main request queue */
    private static final java.util.concurrent.ExecutorService FILES = java.util.concurrent.Executors.newFixedThreadPool(3);
    /** width/height of photos being uploaded, read from the first uploaded part (JPEG header) */
    private static final java.util.concurrent.ConcurrentHashMap<Long, int[]> DIMS = new java.util.concurrent.ConcurrentHashMap<>();


    public static final String SOON_TEXT = "COMING_SOON";
    public static final long SYSTEM_USER_ID = 1000;

    private static final Pattern LOUD = Pattern.compile(
            "^TL_(messages|channels|contacts|account)_(create|edit|delete|forward|sendMedia|sendMultiMedia|sendInlineBotResult|sendReaction|sendVote|invite|join|leave|add|block|unblock|import|updateProfile|updateUsername|checkUsername|setPrivacy|report|togglePeerTranslations|startBot)");

    private static long lastSoonToast;

    /** Everything below works on "the current account": the one whose request is being handled on this thread. */
    private static final ThreadLocal<Integer> CUR = new ThreadLocal<>();

    private static int cur() {
        Integer a = CUR.get();
        return a == null ? 0 : a;
    }

    private static String k(String name) {
        int a = cur();
        return a == 0 ? name : name + "_" + a;
    }

    /** Live-update state of one signed-in account. */
    private static class Poll {
        Thread thread;
        volatile boolean run;
        volatile int gen;
        volatile int localSeen;
        int ev = -1;
        int eph = -1;
        final java.util.HashSet<Long> online = new java.util.HashSet<>();
        boolean onlineKnown;
    }

    private static final Poll[] POLLS = new Poll[8];

    private static synchronized Poll poll(int account) {
        if (POLLS[account] == null) {
            POLLS[account] = new Poll();
        }
        return POLLS[account];
    }

    // ---------------------------------------------------------------- storage

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("metagram", Context.MODE_PRIVATE);
    }

    public static String getToken() {
        return prefs().getString(k("token"), null);
    }

    public static void saveSession(String token, long userId, String username) {
        prefs().edit().putString(k("token"), token).putLong(k("uid"), userId).putString(k("uname"), username).apply();
    }

    public static void clearSession() {
        Poll ps = poll(cur());
        ps.run = false;
        ps.gen++;
        ps.ev = -1;
        ps.eph = -1;
        ps.localSeen = 0;
        ps.online.clear();
        ps.onlineKnown = false;
        prefs().edit().remove(k("token")).remove(k("uid")).remove(k("uname")).remove(k("evcur")).apply();
    }

    /** Shows our name wherever the app (or a downloaded language pack) says Telegram. Links are left alone. */
    public static String brand(String s) {
        if (s == null) {
            return null;
        }
        if (s.indexOf("Telegram") < 0 && s.indexOf("\u062A\u0644\u06AF\u0631\u0627\u0645") < 0) {
            return s;
        }
        if (s.contains("://") || s.contains("t.me") || s.contains("telegram.org") || s.contains("telegram.me")
                || s.contains("@telegram") || s.contains("@Telegram")) {
            return s;
        }
        return s.replace("Telegram", "Metagram").replace("\u062A\u0644\u06AF\u0631\u0627\u0645", "\u0645\u062A\u0627\u06AF\u0631\u0627\u0645");
    }

    /** What the app shows where Telegram shows a phone number: the e-mail address (when known), else @username. */
    public static String phoneText(TLRPC.User u) {
        if (u == null) {
            return "";
        }
        if (u.phone != null && u.phone.indexOf('@') >= 0) {
            return u.phone;
        }
        return u.username != null && u.username.length() > 0 ? "@" + u.username : "";
    }

    /** Wording that changes from "phone number" to "email" (works for both the Persian language pack and English). */
    public static String brand(String key, String s) {
        if (key != null) {
            boolean fa = LocaleController.isRTL;
            switch (key) {
                case "PrivacyPhone":
                    return fa ? "\u0627\u06CC\u0645\u06CC\u0644" : "Email";
                case "PrivacyPhoneTitle":
                    return fa ? "\u0686\u0647 \u06A9\u0633\u06CC \u0645\u06CC\u200C\u062A\u0648\u0627\u0646\u062F \u0627\u06CC\u0645\u06CC\u0644 \u0645\u0646 \u0631\u0627 \u0628\u0628\u06CC\u0646\u062F\u061F" : "Who can see my email?";
                case "PrivacyPhoneTitle2":
                    return fa ? "\u0686\u0647 \u06A9\u0633\u06CC \u0645\u06CC\u200C\u062A\u0648\u0627\u0646\u062F \u0645\u0646 \u0631\u0627 \u0628\u0627 \u0627\u06CC\u0645\u06CC\u0644 \u067E\u06CC\u062F\u0627 \u06A9\u0646\u062F\u061F" : "Who can find me by my email?";
                case "PrivacyPhoneInfo3":
                    return fa ? "\u0627\u06AF\u0631 \u00AB\u0645\u062E\u0627\u0637\u0628\u06CC\u0646 \u0645\u0646\u00BB \u0631\u0627 \u0627\u0646\u062A\u062E\u0627\u0628 \u06A9\u0646\u06CC\u062F\u060C \u06A9\u0633\u06CC \u0646\u0645\u06CC\u200C\u062A\u0648\u0627\u0646\u062F \u0634\u0645\u0627 \u0631\u0627 \u0628\u0627 \u0627\u06CC\u0645\u06CC\u0644 \u067E\u06CC\u062F\u0627 \u06A9\u0646\u062F\u061B \u0627\u0645\u0627 \u0628\u0627 \u0646\u0627\u0645 \u06A9\u0627\u0631\u0628\u0631\u06CC \u0647\u0645\u0686\u0646\u0627\u0646 \u067E\u06CC\u062F\u0627 \u0645\u06CC\u200C\u0634\u0648\u06CC\u062F." : "With \u201CMy Contacts\u201D nobody can find you by email, but your username still works.";
                case "Contacts":
                case "MainTabsContacts":
                    return fa ? "\u0622\u0646\u0644\u0627\u06CC\u0646" : "Online";
                case "YourContacts":
                    return fa ? "\u0622\u0646\u0644\u0627\u06CC\u0646\u200C\u0647\u0627\u06CC \u0645\u062A\u0627\u06AF\u0631\u0627\u0645" : "Online on Metagram";
                case "PhoneMobile":
                    return fa ? "\u0627\u06CC\u0645\u06CC\u0644" : "Email";
                case "CustomCallInfo":
                    return "";
                case "WhoCanCallMe":
                    return fa ? "\u0686\u0647 \u06A9\u0633\u06CC \u0645\u06CC\u200C\u062A\u0648\u0627\u0646\u062F \u0645\u0631\u0627 \u062F\u0631 \u062A\u0628 \u0627\u0641\u0631\u0627\u062F \u0622\u0646\u0644\u0627\u06CC\u0646 \u0628\u0628\u06CC\u0646\u062F\u061F" : "Who can see me in the online people tab?";
                case "WhoCanCallMeInfo":
                    return fa ? "\u0627\u06AF\u0631 \u00AB\u0647\u06CC\u0686\u200C\u06A9\u0633\u00BB \u0631\u0627 \u0627\u0646\u062A\u062E\u0627\u0628 \u06A9\u0646\u06CC\u062F\u060C \u0648\u0642\u062A\u06CC \u0622\u0646\u0644\u0627\u06CC\u0646 \u0647\u0633\u062A\u06CC\u062F \u062F\u0631 \u062A\u0628 \u00AB\u0622\u0646\u0644\u0627\u06CC\u0646\u00BB \u062F\u06CC\u062F\u0647 \u0646\u0645\u06CC\u200C\u0634\u0648\u06CC\u062F." : "With \u201CNobody\u201D you will not be listed in the Online tab while you are online.";
                case "PrivacyPhoneInfo":
                    return fa ? "\u0627\u06AF\u0631 \u00AB\u0647\u0645\u0647\u00BB \u0631\u0627 \u0627\u0646\u062A\u062E\u0627\u0628 \u06A9\u0646\u06CC\u062F\u060C \u0647\u0645\u0647 \u0627\u06CC\u0645\u06CC\u0644 \u0634\u0645\u0627 \u0631\u0627 \u0645\u06CC\u200C\u0628\u06CC\u0646\u0646\u062F\u061B \u0628\u0627 \u00AB\u0647\u06CC\u0686\u200C\u06A9\u0633\u00BB \u0641\u0642\u0637 \u062E\u0648\u062F\u062A\u0627\u0646 \u0645\u06CC\u200C\u0628\u06CC\u0646\u06CC\u062F." : "With \u201CEverybody\u201D anyone can see your email; with \u201CNobody\u201D only you can.";
                case "TapToChangePhone":
                    return fa ? "\u0628\u0631\u0627\u06CC \u062A\u063A\u06CC\u06CC\u0631 \u0627\u06CC\u0645\u06CC\u0644\u060C \u0628\u0632\u0646\u06CC\u062F" : "Tap to change email";
                default:
                    break;
            }
        }
        return brand(s);
    }

    private static final java.util.concurrent.ConcurrentHashMap<Integer, String> RES_KEYS = new java.util.concurrent.ConcurrentHashMap<>();

    private static java.util.HashMap<Integer, String> KNOWN_KEYS;

    private static synchronized String knownKey(int res) {
        if (KNOWN_KEYS == null) {
            java.util.HashMap<Integer, String> m = new java.util.HashMap<>();
            m.put(R.string.Contacts, "Contacts");
            m.put(R.string.MainTabsContacts, "MainTabsContacts");
            m.put(R.string.YourContacts, "YourContacts");
            m.put(R.string.PhoneMobile, "PhoneMobile");
            m.put(R.string.PrivacyPhone, "PrivacyPhone");
            m.put(R.string.PrivacyPhoneTitle, "PrivacyPhoneTitle");
            m.put(R.string.PrivacyPhoneTitle2, "PrivacyPhoneTitle2");
            m.put(R.string.PrivacyPhoneInfo, "PrivacyPhoneInfo");
            m.put(R.string.PrivacyPhoneInfo3, "PrivacyPhoneInfo3");
            m.put(R.string.WhoCanCallMe, "WhoCanCallMe");
            m.put(R.string.WhoCanCallMeInfo, "WhoCanCallMeInfo");
            m.put(R.string.CustomCallInfo, "CustomCallInfo");
            m.put(R.string.TapToChangePhone, "TapToChangePhone");
            KNOWN_KEYS = m;
        }
        return KNOWN_KEYS.get(res);
    }

    /** Key of a string resource (the same as Telegram's string key); used when the caller passed only the resource id. */
    public static String resKey(int res) {
        if (res == 0) {
            return null;
        }
        return knownKey(res);
    }

    public static String onlineTabLabel() {
        return LocaleController.isRTL ? "\u0646\u0645\u0627\u06CC\u0634 \u062F\u0631 \u062A\u0628 \u0627\u0641\u0631\u0627\u062F \u0622\u0646\u0644\u0627\u06CC\u0646" : "Show in online people tab";
    }

    public static long myId() {
        return prefs().getLong(k("uid"), 0);
    }

    // ---------------------------------------------------------------- entry point

    /** Always returns true: every request is answered here, nothing goes to Telegram. */
    private static boolean telegramNetworkOn;

    /** Language packs (Persian etc.) are the one thing downloaded from Telegram's own servers. */
    private static boolean isLangPack(TLObject req) {
        return req.getClass().getSimpleName().toLowerCase().startsWith("tl_langpack_");
    }

    public static boolean handle(final int account, final TLObject req, final RequestDelegate cb, final RequestDelegateTimestamp cbTs) {
        if (isLangPack(req)) {
            synchronized (MetagramShim.class) {
                if (!telegramNetworkOn) {
                    telegramNetworkOn = true;
                    try {
                        org.telegram.tgnet.ConnectionsManager.native_setNetworkAvailable(account, true, ApplicationLoader.getCurrentNetworkType(), false);
                        org.telegram.tgnet.ConnectionsManager.native_resumeNetwork(account, false);
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                }
            }
            return false; // let the normal Telegram connection answer this one
        }
        boolean fast = req instanceof TLRPC.TL_messages_setTyping || req instanceof TLRPC.TL_messages_readHistory
                || req instanceof org.telegram.tgnet.tl.TL_account.updateStatus;
        Runnable job = () -> {
            CUR.set(account);
            try {
                dispatch(account, req, cb, cbTs);
            } catch (MetagramApi.ApiException e) {
                if ("AUTH".equals(e.code)) {
                    sessionKilled(account);
                }
                respond(cb, cbTs, null, err(400, e.code == null ? "METAGRAM_INTERNAL" : e.code));
            } catch (Throwable e) {
                FileLog.e(e);
                respond(cb, cbTs, null, err(400, "METAGRAM_INTERNAL"));
            }
        };
        boolean files = req instanceof TLRPC.TL_upload_saveFilePart || req instanceof TLRPC.TL_upload_saveBigFilePart
                || req instanceof TLRPC.TL_upload_getFile || req instanceof TLRPC.TL_messages_translateText
                || req instanceof TLRPC.TL_messages_summarizeText || req instanceof TLRPC.TL_messages_composeMessageWithAI;
        if (fast) FAST.execute(job); else if (files) FILES.execute(job); else Utilities.globalQueue.postRunnable(job);
        return true;
    }

    /** The server no longer knows this session (it was ended from another device): sign out here too. */
    static void sessionKilled(final int account) {
        CUR.set(account);
        if (getToken() == null) {
            return;
        }
        clearSession();
        AndroidUtilities.runOnUIThread(() -> {
            try {
                MessagesController.getInstance(account).performLogout(0);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    private static void dispatch(int account, TLObject req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        if (req instanceof TLRPC.TL_auth_sendCode) {
            emailCode(((TLRPC.TL_auth_sendCode) req).phone_number, cb, cbTs);
            return;
        } else if (req instanceof TLRPC.TL_auth_resendCode) {
            emailCode(((TLRPC.TL_auth_resendCode) req).phone_number, cb, cbTs);
            return;
        } else if (req instanceof TLRPC.TL_auth_signIn) {
            TLRPC.TL_auth_signIn si = (TLRPC.TL_auth_signIn) req;
            emailVerify(si.phone_number, si.phone_code, null, null, cb, cbTs);
            return;
        } else if (req instanceof TLRPC.TL_auth_signUp) {
            TLRPC.TL_auth_signUp su = (TLRPC.TL_auth_signUp) req;
            String saved;
            synchronized (pendingCodes) {
                saved = pendingCodes.get(su.phone_number);
            }
            if (saved == null) {
                respond(cb, cbTs, null, err(400, "PHONE_CODE_EXPIRED"));
            } else {
                emailVerify(su.phone_number, saved, su.first_name, su.last_name, cb, cbTs);
            }
            return;
        } else if (req instanceof TLRPC.TL_auth_cancelCode) {
            respond(cb, cbTs, new TLRPC.TL_boolTrue(), null);
            return;
        }
        String token = getToken();
        if (token == null) {
            respond(cb, cbTs, null, err(400, "NO_SESSION"));
            return;
        }
        startPolling(account);

        if (req instanceof TLRPC.TL_updates_getState) {
            JSONObject s = api("state", token, null);
            TLRPC.TL_updates_state st = new TLRPC.TL_updates_state();
            st.pts = s.optInt("last");
            st.date = (int) (System.currentTimeMillis() / 1000);
            respond(cb, cbTs, st, null);
        } else if (req instanceof TLRPC.TL_updates_getDifference) {
            difference(token, (TLRPC.TL_updates_getDifference) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_getDialogs) {
            dialogs(token, (TLRPC.TL_messages_getDialogs) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_getPinnedDialogs) {
            TLRPC.TL_messages_peerDialogs r = new TLRPC.TL_messages_peerDialogs();
            r.state = stateOf(api("state", token, null));
            respond(cb, cbTs, r, null);
        } else if (req instanceof TLRPC.TL_messages_getPeerDialogs) {
            peerDialogs(token, (TLRPC.TL_messages_getPeerDialogs) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_getHistory) {
            history(token, (TLRPC.TL_messages_getHistory) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_sendMessage) {
            send(token, (TLRPC.TL_messages_sendMessage) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_getFullChat) {
            fullChat(token, cb, cbTs);
        } else if (req instanceof TLRPC.TL_users_getUsers) {
            users(token, (TLRPC.TL_users_getUsers) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_readHistory) {
            TLRPC.TL_messages_readHistory rh = (TLRPC.TL_messages_readHistory) req;
            long rp = peerOf(rh.peer);
            if (rp >= 0 && rh.max_id > 0) {
                JSONObject p = new JSONObject();
                p.put("peer", rp);
                p.put("max_id", rh.max_id);
                try {
                    api("read", token, p);
                } catch (MetagramApi.ApiException ignore) {
                }
            }
            TLRPC.TL_messages_affectedMessages r = new TLRPC.TL_messages_affectedMessages();
            r.pts = MessagesStorage.getInstance(account).getLastPtsValue();
            r.pts_count = 0;
            respond(cb, cbTs, r, null);
        } else if (req instanceof TLRPC.TL_auth_logOut) {
            clearSession();
            respond(cb, cbTs, new TLRPC.TL_auth_loggedOut(), null);
        } else if (req instanceof org.telegram.tgnet.tl.TL_account.updateStatus) {
            respond(cb, cbTs, new TLRPC.TL_boolTrue(), null);
        } else if (req instanceof TLRPC.TL_messages_setTyping) {
            TLRPC.TL_messages_setTyping st = (TLRPC.TL_messages_setTyping) req;
            long tp = peerOf(st.peer);
            if (tp >= 0 && st.action instanceof TLRPC.TL_sendMessageTypingAction) {
                JSONObject p = new JSONObject();
                p.put("peer", tp);
                p.put("fg", 1);
                try {
                    api("typing", token, p);
                } catch (MetagramApi.ApiException ignore) {
                }
            }
            respond(cb, cbTs, new TLRPC.TL_boolTrue(), null);
        } else if (req instanceof TLRPC.TL_messages_editMessage) {
            editMessage(token, (TLRPC.TL_messages_editMessage) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_deleteMessages) {
            TLRPC.TL_messages_deleteMessages dm = (TLRPC.TL_messages_deleteMessages) req;
            JSONObject p = new JSONObject();
            JSONArray ids = new JSONArray();
            for (Integer i : dm.id) {
                ids.put(i.intValue());
            }
            p.put("ids", ids);
            p.put("revoke", dm.revoke);
            api("delete", token, p);
            TLRPC.TL_messages_affectedMessages am = new TLRPC.TL_messages_affectedMessages();
            am.pts = MessagesStorage.getInstance(account).getLastPtsValue();
            am.pts_count = 0;
            respond(cb, cbTs, am, null);
        } else if (req instanceof TLRPC.TL_messages_forwardMessages) {
            forwardMessages(token, (TLRPC.TL_messages_forwardMessages) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_getMessages) {
            getMessages(token, (TLRPC.TL_messages_getMessages) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_upload_saveFilePart || req instanceof TLRPC.TL_upload_saveBigFilePart) {
            savePart(token, req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_sendMedia) {
            sendMedia(token, (TLRPC.TL_messages_sendMedia) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_upload_getFile) {
            getFile(token, (TLRPC.TL_upload_getFile) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_search) {
            searchMessages(token, (TLRPC.TL_messages_search) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_updatePinnedMessage) {
            pinMessage(token, (TLRPC.TL_messages_updatePinnedMessage) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_sendReaction) {
            sendReaction(token, (TLRPC.TL_messages_sendReaction) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_translateText) {
            aiTranslate(token, (TLRPC.TL_messages_translateText) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_summarizeText) {
            aiSummarize(token, (TLRPC.TL_messages_summarizeText) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_composeMessageWithAI) {
            aiCompose(token, (TLRPC.TL_messages_composeMessageWithAI) req, cb, cbTs);
        } else if (req instanceof org.telegram.tgnet.tl.TL_account.sendChangePhoneCode) {
            changeEmailCode(((org.telegram.tgnet.tl.TL_account.sendChangePhoneCode) req).phone_number, token, cb, cbTs);
        } else if (req instanceof org.telegram.tgnet.tl.TL_account.changePhone) {
            org.telegram.tgnet.tl.TL_account.changePhone cp = (org.telegram.tgnet.tl.TL_account.changePhone) req;
            JSONObject p = new JSONObject();
            p.put("email", cp.phone_number == null ? "" : cp.phone_number.trim().toLowerCase());
            p.put("code", cp.phone_code == null ? "" : cp.phone_code.trim());
            try {
                JSONObject r = api("email_change_verify", token, p);
                respond(cb, cbTs, mkUserJson(r.getJSONObject("me"), myId()), null);
            } catch (MetagramApi.ApiException e) {
                String t = "CODE_INVALID".equals(e.code) ? "PHONE_CODE_INVALID" : "CODE_EXPIRED".equals(e.code) ? "PHONE_CODE_EXPIRED" : loginErrorText(e.code);
                respond(cb, cbTs, null, err(400, t));
            }
        } else if (req instanceof TLRPC.TL_contacts_getContacts) {
            contacts(token, cb, cbTs);
        } else if (req instanceof TLRPC.TL_users_getFullUser) {
            fullUser(token, (TLRPC.TL_users_getFullUser) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_contacts_search) {
            search(token, ((TLRPC.TL_contacts_search) req).q, cb, cbTs);
        } else if (req instanceof TLRPC.TL_contacts_resolveUsername) {
            resolve(token, ((TLRPC.TL_contacts_resolveUsername) req).username, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_getPeerSettings) {
            TLRPC.TL_messages_peerSettings ps = new TLRPC.TL_messages_peerSettings();
            ps.settings = new TLRPC.TL_peerSettings();
            respond(cb, cbTs, ps, null);
        } else if (req instanceof org.telegram.tgnet.tl.TL_account.updateProfile) {
            org.telegram.tgnet.tl.TL_account.updateProfile up = (org.telegram.tgnet.tl.TL_account.updateProfile) req;
            JSONObject p = new JSONObject();
            if ((up.flags & 1) != 0) {
                p.put("first", up.first_name == null ? "" : up.first_name);
            }
            if ((up.flags & 2) != 0) {
                p.put("last", up.last_name == null ? "" : up.last_name);
            }
            if ((up.flags & 4) != 0) {
                p.put("bio", up.about == null ? "" : up.about);
            }
            JSONObject r = api("profile_set", token, p);
            respond(cb, cbTs, mkUserJson(r.getJSONObject("me"), myId()), null);
        } else if (req instanceof org.telegram.tgnet.tl.TL_account.checkUsername) {
            JSONObject p = new JSONObject();
            p.put("username", ((org.telegram.tgnet.tl.TL_account.checkUsername) req).username);
            JSONObject r = api("username_check", token, p);
            if (!r.optBoolean("valid")) {
                respond(cb, cbTs, null, err(400, "USERNAME_INVALID"));
            } else {
                respond(cb, cbTs, r.optBoolean("available") ? new TLRPC.TL_boolTrue() : new TLRPC.TL_boolFalse(), null);
            }
        } else if (req instanceof org.telegram.tgnet.tl.TL_account.updateUsername) {
            JSONObject p = new JSONObject();
            String un = ((org.telegram.tgnet.tl.TL_account.updateUsername) req).username;
            p.put("username", un == null ? "" : un);
            JSONObject r = api("username_set", token, p);
            JSONObject me = r.getJSONObject("me");
            saveSession(token, me.optLong("id"), me.optString("username"));
            respond(cb, cbTs, mkUserJson(me, myId()), null);
        } else if (req instanceof org.telegram.tgnet.tl.TL_account.getPrivacy) {
            privacyGet(token, ((org.telegram.tgnet.tl.TL_account.getPrivacy) req).key, cb, cbTs);
        } else if (req instanceof org.telegram.tgnet.tl.TL_account.setPrivacy) {
            privacySet(token, (org.telegram.tgnet.tl.TL_account.setPrivacy) req, cb, cbTs);
        } else if (req instanceof org.telegram.tgnet.tl.TL_account.getAuthorizations) {
            authorizations(token, cb, cbTs);
        } else if (req instanceof org.telegram.tgnet.tl.TL_account.resetAuthorization) {
            JSONObject p = new JSONObject();
            p.put("id", ((org.telegram.tgnet.tl.TL_account.resetAuthorization) req).hash);
            api("kill", token, p);
            respond(cb, cbTs, new TLRPC.TL_boolTrue(), null);
        } else if (req instanceof TLRPC.TL_auth_resetAuthorizations) {
            api("kill_others", token, null);
            respond(cb, cbTs, new TLRPC.TL_boolTrue(), null);
        } else {
            soon(req);
            respond(cb, cbTs, null, err(400, SOON_TEXT));
        }
    }

    // ---------------------------------------------------------------- handlers

    private static void difference(String token, TLRPC.TL_updates_getDifference req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        JSONObject p = new JSONObject();
        p.put("since", req.pts);
        p.put("wait", 0);
        JSONObject r = api("poll", token, p);
        JSONArray ms = r.optJSONArray("messages");
        int date = (int) (System.currentTimeMillis() / 1000);
        if (ms == null || ms.length() == 0) {
            TLRPC.TL_updates_differenceEmpty e = new TLRPC.TL_updates_differenceEmpty();
            e.date = date;
            e.seq = 0;
            respond(cb, cbTs, e, null);
            return;
        }
        long me = myId();
        int last = r.optInt("last");
        int lastRowId = ms.getJSONObject(ms.length() - 1).optInt("id");
        boolean more = lastRowId < last;
        TLRPC.updates_Difference d = more ? new TLRPC.TL_updates_differenceSlice() : new TLRPC.TL_updates_difference();
        for (int i = 0; i < ms.length(); i++) {
            d.new_messages.add(mkMessage(ms.getJSONObject(i), me, true));
        }
        addPeople(d.users, d.chats, r);
        TLRPC.TL_updates_state st = new TLRPC.TL_updates_state();
        st.pts = more ? lastRowId : last;
        st.date = date;
        if (more) {
            d.intermediate_state = st;
        } else {
            d.state = st;
        }
        respond(cb, cbTs, d, null);
    }

    private static void dialogs(String token, TLRPC.TL_messages_getDialogs req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        TLRPC.TL_messages_dialogs res = new TLRPC.TL_messages_dialogs();
        if (req.folder_id == 0 && req.offset_id == 0 && req.offset_date == 0) {
            fillDialogs(token, null, res.dialogs, res.messages, res.chats, res.users);
        }
        res.count = res.dialogs.size();
        respond(cb, cbTs, res, null);
    }

    private static void peerDialogs(String token, TLRPC.TL_messages_getPeerDialogs req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        TLRPC.TL_messages_peerDialogs res = new TLRPC.TL_messages_peerDialogs();
        java.util.HashSet<Long> wanted = new java.util.HashSet<>();
        for (TLRPC.InputDialogPeer idp : req.peers) {
            if (idp instanceof TLRPC.TL_inputDialogPeer) {
                long pp = peerOf(((TLRPC.TL_inputDialogPeer) idp).peer);
                if (pp >= 0) {
                    wanted.add(pp);
                }
            }
        }
        fillDialogs(token, wanted.isEmpty() ? null : wanted, res.dialogs, res.messages, res.chats, res.users);
        res.state = stateOf(api("state", token, null));
        respond(cb, cbTs, res, null);
    }

    private static void fillDialogs(String token, java.util.Set<Long> wanted, ArrayList<TLRPC.Dialog> dialogs, ArrayList<TLRPC.Message> messages,
                                    ArrayList<TLRPC.Chat> chats, ArrayList<TLRPC.User> users) throws Exception {
        JSONObject r = api("dialogs", token, null);
        addPeople(users, chats, r);
        JSONArray ds = r.optJSONArray("dialogs");
        long me = myId();
        if (ds == null) {
            return;
        }
        for (int i = 0; i < ds.length(); i++) {
            JSONObject dj = ds.getJSONObject(i);
            long p = dj.optLong("p");
            if (wanted != null && !wanted.contains(p)) {
                continue;
            }
            TLRPC.Message m = mkMessage(dj.getJSONObject("m"), me, false);
            messages.add(m);
            TLRPC.TL_dialog d = new TLRPC.TL_dialog();
            if (p == 0) {
                d.peer = chatPeer();
                d.id = -MetagramConfig.GROUP_ID;
            } else {
                TLRPC.TL_peerUser pu = new TLRPC.TL_peerUser();
                pu.user_id = p;
                d.peer = pu;
                d.id = p;
            }
            d.top_message = m.id;
            d.read_inbox_max_id = dj.optInt("read_in");
            d.read_outbox_max_id = dj.optInt("read_out");
            d.unread_count = dj.optInt("unread");
            d.last_message_date = m.date;
            d.notify_settings = new TLRPC.TL_peerNotifySettings();
            dialogs.add(d);
        }
    }

    /** 0 = the public group, otherwise the user id (own id = saved messages), -1 = not supported. */
    private static long peerOf(TLRPC.InputPeer p) {
        if (p instanceof TLRPC.TL_inputPeerChat && p.chat_id == MetagramConfig.GROUP_ID) {
            return 0;
        }
        if (p instanceof TLRPC.TL_inputPeerUser) {
            return p.user_id;
        }
        if (p instanceof TLRPC.TL_inputPeerSelf) {
            return myId();
        }
        return -1;
    }

    private static void history(String token, TLRPC.TL_messages_getHistory req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
        long hp = peerOf(req.peer);
        if (hp >= 0) {
            JSONObject p = new JSONObject();
            p.put("peer", hp);
            int before = req.offset_id;
            if (req.add_offset < 0 && before > 0) {
                before = before - req.add_offset + 1;
            }
            p.put("before", before);
            p.put("limit", req.limit > 0 ? req.limit : 30);
            JSONObject r = api("history", token, p);
            JSONArray ms = r.optJSONArray("messages");
            long me = myId();
            if (ms != null) {
                for (int i = 0; i < ms.length(); i++) {
                    res.messages.add(mkMessage(ms.getJSONObject(i), me, false));
                }
            }
            addPeople(res.users, res.chats, r);
        }
        res.count = res.messages.size();
        respond(cb, cbTs, res, null);
    }

    private static void send(String token, TLRPC.TL_messages_sendMessage req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        long sp = peerOf(req.peer);
        if (sp < 0) {
            soon(req);
            respond(cb, cbTs, null, err(400, SOON_TEXT));
            return;
        }
        JSONObject p = new JSONObject();
        p.put("peer", sp);
        p.put("text", req.message);
        p.put("rid", String.valueOf(req.random_id));
        if (req.reply_to instanceof TLRPC.TL_inputReplyToMessage && req.reply_to.reply_to_msg_id > 0) {
            p.put("reply", req.reply_to.reply_to_msg_id);
        }
        JSONObject r = api("send", token, p);
        JSONObject mj = r.getJSONObject("message");
        long me = myId();
        TLRPC.Message m = mkMessage(mj, me, false);
        org.telegram.tgnet.tl.TL_update.TL_updateMessageID uid = new org.telegram.tgnet.tl.TL_update.TL_updateMessageID();
        uid.id = m.id;
        uid.random_id = req.random_id;
        org.telegram.tgnet.tl.TL_update.TL_updateNewMessage unm = new org.telegram.tgnet.tl.TL_update.TL_updateNewMessage();
        unm.message = m;
        unm.pts = m.id;
        // ids are shared with other people's private chats, so count the gap since the last message this user can see
        unm.pts_count = Math.max(1, m.id - r.optInt("prev", m.id - 1));
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.updates.add(uid);
        u.updates.add(unm);
        u.date = m.date;
        u.seq = 0;
        addPeople(u.users, u.chats, r);
        respond(cb, cbTs, u, null);
    }

    private static void editMessage(String token, TLRPC.TL_messages_editMessage req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        JSONObject p = new JSONObject();
        p.put("id", req.id);
        p.put("text", req.message == null ? "" : req.message);
        JSONObject r = api("edit", token, p);
        TLRPC.Message m = mkMessage(r.getJSONObject("message"), myId(), false);
        org.telegram.tgnet.tl.TL_update.TL_updateEditMessage ue = new org.telegram.tgnet.tl.TL_update.TL_updateEditMessage();
        ue.message = m;
        ue.pts = MessagesStorage.getInstance(cur()).getLastPtsValue();
        ue.pts_count = 0;
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.updates.add(ue);
        u.date = (int) (System.currentTimeMillis() / 1000);
        u.seq = 0;
        addPeople(u.users, u.chats, r);
        respond(cb, cbTs, u, null);
    }

    private static void forwardMessages(String token, TLRPC.TL_messages_forwardMessages req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        long to = peerOf(req.to_peer);
        if (to < 0) {
            soon(req);
            respond(cb, cbTs, null, err(400, SOON_TEXT));
            return;
        }
        JSONObject p = new JSONObject();
        JSONArray ids = new JSONArray();
        for (Integer i : req.id) {
            ids.put(i.intValue());
        }
        JSONArray rids = new JSONArray();
        for (Long l : req.random_id) {
            rids.put(String.valueOf(l));
        }
        p.put("ids", ids);
        p.put("rids", rids);
        p.put("to_peer", to);
        JSONObject r = api("forward", token, p);
        JSONArray ms = r.optJSONArray("messages");
        long me = myId();
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        int prev = r.optInt("prev", 0);
        if (ms != null) {
            for (int i = 0; i < ms.length(); i++) {
                JSONObject mj = ms.getJSONObject(i);
                TLRPC.Message m = mkMessage(mj, me, false);
                org.telegram.tgnet.tl.TL_update.TL_updateMessageID uid = new org.telegram.tgnet.tl.TL_update.TL_updateMessageID();
                uid.id = m.id;
                try {
                    uid.random_id = Long.parseLong(mj.optString("rid", "0"));
                } catch (NumberFormatException e) {
                    uid.random_id = 0;
                }
                org.telegram.tgnet.tl.TL_update.TL_updateNewMessage unm = new org.telegram.tgnet.tl.TL_update.TL_updateNewMessage();
                unm.message = m;
                unm.pts = m.id;
                unm.pts_count = Math.max(1, m.id - (prev > 0 ? prev : m.id - 1));
                prev = m.id;
                u.updates.add(uid);
                u.updates.add(unm);
            }
        }
        u.date = (int) (System.currentTimeMillis() / 1000);
        u.seq = 0;
        addPeople(u.users, u.chats, r);
        respond(cb, cbTs, u, null);
    }

    private static void getMessages(String token, TLRPC.TL_messages_getMessages req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        JSONObject p = new JSONObject();
        JSONArray ids = new JSONArray();
        for (Integer i : req.id) {
            ids.put(i.intValue());
        }
        p.put("ids", ids);
        JSONObject r = api("get", token, p);
        TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
        JSONArray ms = r.optJSONArray("messages");
        long me = myId();
        if (ms != null) {
            for (int i = 0; i < ms.length(); i++) {
                res.messages.add(mkMessage(ms.getJSONObject(i), me, false));
            }
        }
        addPeople(res.users, res.chats, r);
        res.count = res.messages.size();
        respond(cb, cbTs, res, null);
    }

    private static void changeEmailCode(String email, String token, RequestDelegate cb, RequestDelegateTimestamp cbTs) {
        try {
            JSONObject b = new JSONObject();
            b.put("email", email == null ? "" : email.trim().toLowerCase());
            JSONObject r = api("email_change_send", token, b);
            TLRPC.TL_auth_sentCode sc = new TLRPC.TL_auth_sentCode();
            TLRPC.TL_auth_sentCodeTypeSms type = new TLRPC.TL_auth_sentCodeTypeSms();
            type.length = 6;
            sc.type = type;
            sc.phone_code_hash = "metagram";
            sc.next_type = new TLRPC.TL_auth_codeTypeSms();
            sc.timeout = r.optInt("wait", 60);
            sc.flags = 2 | 4;
            respond(cb, cbTs, sc, null);
        } catch (MetagramApi.ApiException e) {
            respond(cb, cbTs, null, err(400, loginErrorText(e.code)));
        } catch (Throwable e) {
            FileLog.e(e);
            respond(cb, cbTs, null, err(400, loginErrorText("NETWORK")));
        }
    }

    private static void fullChat(String token, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        JSONObject r = api("state", token, null);
        TLRPC.TL_messages_chatFull res = new TLRPC.TL_messages_chatFull();
        TLRPC.TL_chatFull f = new TLRPC.TL_chatFull();
        f.id = MetagramConfig.GROUP_ID;
        f.about = "";
        f.notify_settings = new TLRPC.TL_peerNotifySettings();
        TLRPC.TL_chatParticipants ps = new TLRPC.TL_chatParticipants();
        ps.chat_id = MetagramConfig.GROUP_ID;
        ps.version = 1;
        JSONArray us = r.optJSONArray("users");
        if (us != null) {
            for (int i = 0; i < us.length(); i++) {
                long id = us.getJSONObject(i).optLong("id");
                if (id == SYSTEM_USER_ID) {
                    continue;
                }
                TLRPC.TL_chatParticipant cp = new TLRPC.TL_chatParticipant();
                cp.user_id = id;
                cp.inviter_id = id;
                cp.date = (int) (System.currentTimeMillis() / 1000);
                ps.participants.add(cp);
            }
        }
        f.participants = ps;
        res.full_chat = f;
        addPeople(res.users, res.chats, r);
        respond(cb, cbTs, res, null);
    }

    private static void users(String token, TLRPC.TL_users_getUsers req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        JSONObject r = api("state", token, null);
        ArrayList<TLRPC.User> all = new ArrayList<>();
        addPeople(all, new ArrayList<TLRPC.Chat>(), r);
        org.telegram.tgnet.Vector<TLRPC.User> v = new org.telegram.tgnet.Vector<TLRPC.User>(null);
        for (TLRPC.InputUser iu : req.id) {
            long want = 0;
            if (iu instanceof TLRPC.TL_inputUserSelf) {
                want = myId();
            } else if (iu instanceof TLRPC.TL_inputUser) {
                want = iu.user_id;
            }
            for (TLRPC.User u : all) {
                if (u.id == want) {
                    v.objects.add(u);
                }
            }
        }
        respond(cb, cbTs, v, null);
    }

    /** The "contacts" list is the list of people who are online right now (and allow to be shown there). */
    private static void contacts(String token, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        JSONObject r = api("online", token, null);
        TLRPC.TL_contacts_contacts res = new TLRPC.TL_contacts_contacts();
        long me = myId();
        JSONArray us = r.optJSONArray("users");
        if (us != null) {
            for (int i = 0; i < us.length(); i++) {
                JSONObject u = us.getJSONObject(i);
                long id = u.optLong("id");
                if (id == me || id == SYSTEM_USER_ID) {
                    continue;
                }
                TLRPC.TL_contact c = new TLRPC.TL_contact();
                c.user_id = id;
                c.mutual = true;
                res.contacts.add(c);
                res.users.add(mkUserJson(u, me));
            }
        }
        res.saved_count = 0;
        respond(cb, cbTs, res, null);
    }

    private static void fullUser(String token, TLRPC.TL_users_getFullUser req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        long id = req.id instanceof TLRPC.TL_inputUserSelf ? myId() : req.id.user_id;
        JSONObject p = new JSONObject();
        p.put("id", id);
        JSONObject r = api("user", token, p);
        JSONObject uj = r.getJSONObject("user");
        TLRPC.TL_users_userFull res = new TLRPC.TL_users_userFull();
        TLRPC.TL_userFull f = new TLRPC.TL_userFull();
        f.id = id;
        f.about = uj.optString("bio", "");
        if (f.about.length() > 0) {
            f.flags |= 2;
        }
        f.settings = new TLRPC.TL_peerSettings();
        f.notify_settings = new TLRPC.TL_peerNotifySettings();
        res.full_user = f;
        res.users.add(mkUserJson(uj, myId()));
        respond(cb, cbTs, res, null);
    }

    private static void search(String token, String q, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        JSONObject p = new JSONObject();
        p.put("q", q == null ? "" : q);
        JSONObject r = api("find", token, p);
        TLRPC.TL_contacts_found res = new TLRPC.TL_contacts_found();
        JSONArray us = r.optJSONArray("users");
        long me = myId();
        if (us != null) {
            for (int i = 0; i < us.length(); i++) {
                JSONObject u = us.getJSONObject(i);
                TLRPC.TL_peerUser pu = new TLRPC.TL_peerUser();
                pu.user_id = u.optLong("id");
                res.results.add(pu);
                res.users.add(mkUserJson(u, me));
            }
        }
        respond(cb, cbTs, res, null);
    }

    private static void resolve(String token, String username, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        JSONObject p = new JSONObject();
        p.put("username", username == null ? "" : username);
        JSONObject r = api("resolve", token, p);
        JSONObject uj = r.getJSONObject("user");
        TLRPC.TL_contacts_resolvedPeer res = new TLRPC.TL_contacts_resolvedPeer();
        TLRPC.TL_peerUser pu = new TLRPC.TL_peerUser();
        pu.user_id = uj.optLong("id");
        res.peer = pu;
        res.users.add(mkUserJson(uj, myId()));
        respond(cb, cbTs, res, null);
    }

    // privacy: 1 = everybody, 0 = nobody. Phone-number keys mean "email"; the Calls key means "show me in the online tab";
    // the last-seen key is last seen / online status.
    private static TLRPC.PrivacyRule ruleFor(int v) {
        return v == 0 ? new TLRPC.TL_privacyValueDisallowAll() : new TLRPC.TL_privacyValueAllowAll();
    }

    private static String privacyField(TLRPC.InputPrivacyKey key) {
        if (key instanceof TLRPC.TL_inputPrivacyKeyPhoneNumber) {
            return "see";
        } else if (key instanceof TLRPC.TL_inputPrivacyKeyAddedByPhone) {
            return "find";
        } else if (key instanceof TLRPC.TL_inputPrivacyKeyPhoneCall) {
            return "online";
        } else if (key instanceof TLRPC.TL_inputPrivacyKeyStatusTimestamp) {
            return "seen";
        }
        return null;
    }

    private static void privacyGet(String token, TLRPC.InputPrivacyKey key, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        org.telegram.tgnet.tl.TL_account.privacyRules res = new org.telegram.tgnet.tl.TL_account.privacyRules();
        int v = 1;
        String f = privacyField(key);
        if (f != null) {
            JSONObject r = api("privacy_get", token, null);
            v = r.optInt(f, "see".equals(f) ? 0 : 1);
        }
        if ("find".equals(f)) {
            res.rules.add(v == 0 ? new TLRPC.TL_privacyValueAllowContacts() : new TLRPC.TL_privacyValueAllowAll());
            respond(cb, cbTs, res, null);
            return;
        }
        res.rules.add(ruleFor(v));
        respond(cb, cbTs, res, null);
    }

    private static void privacySet(String token, org.telegram.tgnet.tl.TL_account.setPrivacy req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        String f = privacyField(req.key);
        if (f == null) {
            soon(req);
            respond(cb, cbTs, null, err(400, SOON_TEXT));
            return;
        }
        int v = 1;
        for (TLRPC.InputPrivacyRule rule : req.rules) {
            if (rule instanceof TLRPC.TL_inputPrivacyValueDisallowAll) {
                v = 0;
            } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowContacts && "find".equals(f)) {
                v = 0;
            } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowAll) {
                v = 1;
            }
        }
        JSONObject p = new JSONObject();
        p.put(f, v);
        api("privacy_set", token, p);
        org.telegram.tgnet.tl.TL_account.privacyRules res = new org.telegram.tgnet.tl.TL_account.privacyRules();
        res.rules.add("find".equals(f) && v == 0 ? new TLRPC.TL_privacyValueAllowContacts() : ruleFor(v));
        respond(cb, cbTs, res, null);
    }

    private static void authorizations(String token, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        JSONObject r = api("sessions", token, null);
        org.telegram.tgnet.tl.TL_account.authorizations res = new org.telegram.tgnet.tl.TL_account.authorizations();
        res.authorization_ttl_days = 365;
        JSONArray ss = r.optJSONArray("sessions");
        if (ss != null) {
            ArrayList<TLRPC.TL_authorization> list = new ArrayList<>();
            for (int i = 0; i < ss.length(); i++) {
                JSONObject sj = ss.getJSONObject(i);
                TLRPC.TL_authorization a = new TLRPC.TL_authorization();
                a.current = sj.optBoolean("current");
                a.official_app = true;
                a.flags = (a.current ? 1 : 0) | 2;
                a.hash = a.current ? 0 : sj.optLong("id");
                if (a.current) {
                    a.hash = 0;
                }
                String model = sj.optString("model", "");
                a.device_model = model.length() > 0 ? model : "Metagram";
                a.platform = sj.optString("platform", "Android");
                a.system_version = sj.optString("system", "");
                a.api_id = 0;
                a.app_name = "Metagram";
                a.app_version = sj.optString("app", "");
                a.date_created = sj.optInt("created");
                a.date_active = sj.optInt("last");
                a.ip = sj.optString("ip", "");
                a.country = sj.optString("country", "");
                a.region = "";
                if (a.current) {
                    list.add(0, a);
                } else {
                    list.add(a);
                }
                if (!a.current) {
                    // the app identifies a session by hash; the server id is used for it
                    a.hash = sj.optLong("id");
                }
            }
            res.authorizations.addAll(list);
        }
        respond(cb, cbTs, res, null);
    }

    // ---------------------------------------------------------------- builders

    private static TLRPC.Peer chatPeer() {
        TLRPC.TL_peerChat p = new TLRPC.TL_peerChat();
        p.chat_id = MetagramConfig.GROUP_ID;
        return p;
    }

    public static TLRPC.User mkUser(long id, String username, boolean self) {
        return mkUser(id, username, username, self);
    }

    public static TLRPC.User mkUser(long id, String username, String name, boolean self) {
        TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = id;
        u.access_hash = id;
        u.first_name = id == SYSTEM_USER_ID ? MetagramConfig.APP_NAME : (name != null && name.length() > 0 ? name : username);
        u.username = id == SYSTEM_USER_ID ? null : username;
        u.self = self;
        u.photo = new TLRPC.TL_userProfilePhotoEmpty();
        u.status = new TLRPC.TL_userStatusRecently();
        u.flags = 1 | 2 | 8 | 32 | 64;
        return u;
    }

    /** Builds a Telegram user from the server's JSON (first/last name, username, optional email shown where a phone number would be). */
    public static TLRPC.User mkUserJson(JSONObject j, long me) {
        long id = j.optLong("id");
        boolean self = id == me;
        String uname = j.optString("username", "");
        String first = j.optString("first", j.optString("name", ""));
        String last = j.optString("last", "");
        String email = j.optString("email", "");
        TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = id;
        u.access_hash = id;
        boolean system = id == SYSTEM_USER_ID;
        u.first_name = system ? MetagramConfig.APP_NAME : (first.length() > 0 ? first : (uname.length() > 0 ? uname : "?"));
        u.last_name = (!system && last.length() > 0) ? last : null;
        u.username = (!system && uname.length() > 0) ? uname : null;
        u.phone = email.length() > 0 ? email : null;
        u.self = self;
        u.contact = !self && !system;
        u.photo = new TLRPC.TL_userProfilePhotoEmpty();
        int nowSec = (int) (System.currentTimeMillis() / 1000);
        int seenAt = j.optInt("seen");
        if (self) {
            TLRPC.TL_userStatusOnline on = new TLRPC.TL_userStatusOnline();
            on.expires = nowSec + 300;
            u.status = on;
        } else if (!system && j.optBoolean("online")) {
            TLRPC.TL_userStatusOnline on = new TLRPC.TL_userStatusOnline();
            on.expires = nowSec + 90;
            u.status = on;
        } else if (!system && !j.optBoolean("hidden") && seenAt > 0) {
            TLRPC.TL_userStatusOffline off = new TLRPC.TL_userStatusOffline();
            off.expires = seenAt;
            u.status = off;
        } else {
            u.status = new TLRPC.TL_userStatusRecently();
        }
        u.flags = 1 | 2 | 32 | 64;
        if (j.optBoolean("pr")) {
            u.premium = true;
            u.flags |= 268435456;
        }
        if (u.last_name != null) {
            u.flags |= 4;
        }
        if (u.username != null) {
            u.flags |= 8;
        }
        if (u.phone != null) {
            u.flags |= 16;
        }
        if (self) {
            u.flags |= 1024;
        }
        if (u.contact) {
            u.flags |= 2048;
        }
        return u;
    }

    public static TLRPC.Chat mkChat(String title, int count) {
        TLRPC.TL_chat c = new TLRPC.TL_chat();
        c.id = MetagramConfig.GROUP_ID;
        c.title = title;
        c.photo = new TLRPC.TL_chatPhotoEmpty();
        c.participants_count = count;
        c.date = 1700000000;
        c.version = 1;
        // Without default_banned_rights Telegram treats the group as "restricted" and blocks sending.
        // An all-false rights object means nothing is banned. Flag bit 18 keeps it when saved to the local DB.
        c.default_banned_rights = new TLRPC.TL_chatBannedRights();
        c.flags |= 262144;
        return c;
    }

    private static TLRPC.Message mkMessage(JSONObject j, long me, boolean incomingUnread) throws Exception {
        TLRPC.TL_message m = new TLRPC.TL_message();
        m.id = j.getInt("id");
        long from = j.getLong("u");
        TLRPC.TL_peerUser fp = new TLRPC.TL_peerUser();
        fp.user_id = from;
        m.from_id = fp;
        long toPeer = j.optLong("p", 0);
        long dialog;
        if (toPeer == 0) {
            m.peer_id = chatPeer();
            dialog = -MetagramConfig.GROUP_ID;
        } else {
            TLRPC.TL_peerUser pu = new TLRPC.TL_peerUser();
            pu.user_id = from == me ? toPeer : from;
            m.peer_id = pu;
            dialog = pu.user_id;
        }
        m.date = j.getInt("date");
        m.message = j.optString("text", "");
        m.out = from == me;
        m.media = new TLRPC.TL_messageMediaEmpty();
        m.flags = 256 | 512;
        int replyTo = j.optInt("r", 0);
        if (replyTo > 0) {
            TLRPC.TL_messageReplyHeader rh = new TLRPC.TL_messageReplyHeader();
            rh.flags = 16;
            rh.reply_to_msg_id = replyTo;
            m.reply_to = rh;
            m.flags |= 8;
        }
        int editDate = j.optInt("e", 0);
        if (editDate > 0) {
            m.edit_date = editDate;
            m.flags |= 32768;
        }
        String fwdName = j.isNull("fn") ? "" : j.optString("fn", "");
        if (fwdName.length() > 0) {
            TLRPC.TL_messageFwdHeader fh = new TLRPC.TL_messageFwdHeader();
            fh.flags = 32 | 4;
            fh.from_name = fwdName;
            fh.date = m.date;
            m.fwd_from = fh;
            m.flags |= 4;
        }
        String mds = j.isNull("md") ? "" : j.optString("md", "");
        if (mds.length() > 2) {
            try {
                JSONObject md = new JSONObject(mds);
                if ("photo".equals(md.optString("k"))) {
                    m.media = mkPhotoMedia(md, m.date);
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        TLRPC.TL_messageReactions rx = mkReactions(j.optJSONArray("rx"));
        if (rx != null) {
            m.reactions = rx;
            m.flags |= 1048576;
        }
        if (j.optInt("pin", 0) == 1) {
            m.pinned = true;
            m.flags |= 16777216;
        }
        m.dialog_id = dialog;
        m.unread = incomingUnread && !m.out;
        return m;
    }

    private static void addPeople(ArrayList<TLRPC.User> users, ArrayList<TLRPC.Chat> chats, JSONObject r) {
        long me = myId();
        JSONArray us = r.optJSONArray("users");
        if (us != null) {
            for (int i = 0; i < us.length(); i++) {
                JSONObject u = us.optJSONObject(i);
                if (u != null) {
                    users.add(mkUserJson(u, me));
                }
            }
        }
        JSONObject g = r.optJSONObject("group");
        if (g != null) {
            chats.add(mkChat(g.optString("title", "Metagram"), g.optInt("count", 1)));
        }
    }

    private static TLRPC.TL_updates_state stateOf(JSONObject s) {
        TLRPC.TL_updates_state st = new TLRPC.TL_updates_state();
        st.pts = s.optInt("last");
        st.date = (int) (System.currentTimeMillis() / 1000);
        return st;
    }

    // ---------------------------------------------------------------- helpers

    // ---------------------------------------------------------------- photos, search, pin, reactions, AI

    /** width/height of a JPEG from its header, or null */
    private static int[] jpegSize(byte[] b) {
        if (b.length < 4 || (b[0] & 255) != 0xFF || (b[1] & 255) != 0xD8) {
            return null;
        }
        int i = 2;
        while (i + 9 < b.length) {
            if ((b[i] & 255) != 0xFF) {
                i++;
                continue;
            }
            int m = b[i + 1] & 255;
            if (m == 0xFF) {
                i++;
                continue;
            }
            if (m == 0xD8 || m == 0x01 || (m >= 0xD0 && m <= 0xD7)) {
                i += 2;
                continue;
            }
            int len = ((b[i + 2] & 255) << 8) | (b[i + 3] & 255);
            if (m >= 0xC0 && m <= 0xCF && m != 0xC4 && m != 0xC8 && m != 0xCC) {
                int h = ((b[i + 5] & 255) << 8) | (b[i + 6] & 255);
                int w = ((b[i + 7] & 255) << 8) | (b[i + 8] & 255);
                return new int[]{w, h};
            }
            i += 2 + len;
        }
        return null;
    }

    private static TLRPC.Peer peerFor(long p) {
        if (p == 0) {
            return chatPeer();
        }
        TLRPC.TL_peerUser pu = new TLRPC.TL_peerUser();
        pu.user_id = p;
        return pu;
    }

    private static TLRPC.MessageMedia mkPhotoMedia(JSONObject md, int date) throws Exception {
        long fid = Long.parseLong(md.getString("f"));
        TLRPC.TL_photo ph = new TLRPC.TL_photo();
        ph.id = fid;
        ph.access_hash = fid;
        ph.file_reference = new byte[0];
        ph.date = date;
        ph.dc_id = 2;
        TLRPC.TL_photoSize sz = new TLRPC.TL_photoSize();
        sz.type = "x";
        sz.w = Math.max(md.optInt("w", 1280), 1);
        sz.h = Math.max(md.optInt("h", 960), 1);
        sz.size = Math.max(md.optInt("s", 1), 1);
        ph.sizes.add(sz);
        TLRPC.TL_messageMediaPhoto mp = new TLRPC.TL_messageMediaPhoto();
        mp.photo = ph;
        mp.flags = 1;
        return mp;
    }

    private static TLRPC.TL_messageReactions mkReactions(JSONArray rx) throws Exception {
        if (rx == null || rx.length() == 0) {
            return null;
        }
        TLRPC.TL_messageReactions res = new TLRPC.TL_messageReactions();
        for (int i = 0; i < rx.length(); i++) {
            JSONObject o = rx.getJSONObject(i);
            TLRPC.TL_reactionCount rc = new TLRPC.TL_reactionCount();
            TLRPC.TL_reactionEmoji re = new TLRPC.TL_reactionEmoji();
            re.emoticon = o.optString("e");
            rc.reaction = re;
            rc.count = o.optInt("n", 1);
            rc.chosen = o.optInt("me", 0) == 1;
            if (rc.chosen) {
                rc.chosen_order = i;
            }
            res.results.add(rc);
        }
        return res;
    }

    private static void savePart(String token, TLObject req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        long fid;
        int part;
        NativeByteBuffer nb;
        if (req instanceof TLRPC.TL_upload_saveFilePart) {
            fid = ((TLRPC.TL_upload_saveFilePart) req).file_id;
            part = ((TLRPC.TL_upload_saveFilePart) req).file_part;
            nb = ((TLRPC.TL_upload_saveFilePart) req).bytes;
        } else {
            fid = ((TLRPC.TL_upload_saveBigFilePart) req).file_id;
            part = ((TLRPC.TL_upload_saveBigFilePart) req).file_part;
            nb = ((TLRPC.TL_upload_saveBigFilePart) req).bytes;
        }
        nb.rewind();
        byte[] b = new byte[nb.limit()];
        nb.readBytes(b, false);
        nb.rewind();
        if (part == 0) {
            int[] d = jpegSize(b);
            if (d != null) {
                DIMS.put(fid, d);
            }
        }
        JSONObject p = new JSONObject();
        p.put("fid", String.valueOf(fid));
        p.put("part", part);
        p.put("b64", Base64.encodeToString(b, Base64.NO_WRAP));
        api("file_part", token, p);
        respond(cb, cbTs, new TLRPC.TL_boolTrue(), null);
    }

    private static void finishSend(JSONObject r, long randomId, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        JSONObject mj = r.getJSONObject("message");
        TLRPC.Message m = mkMessage(mj, myId(), false);
        org.telegram.tgnet.tl.TL_update.TL_updateMessageID uid = new org.telegram.tgnet.tl.TL_update.TL_updateMessageID();
        uid.id = m.id;
        uid.random_id = randomId;
        org.telegram.tgnet.tl.TL_update.TL_updateNewMessage unm = new org.telegram.tgnet.tl.TL_update.TL_updateNewMessage();
        unm.message = m;
        unm.pts = m.id;
        unm.pts_count = Math.max(1, m.id - r.optInt("prev", m.id - 1));
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.updates.add(uid);
        u.updates.add(unm);
        u.date = m.date;
        u.seq = 0;
        addPeople(u.users, u.chats, r);
        respond(cb, cbTs, u, null);
    }

    private static void sendMedia(String token, TLRPC.TL_messages_sendMedia req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        long sp = peerOf(req.peer);
        if (sp < 0 || !(req.media instanceof TLRPC.TL_inputMediaUploadedPhoto) || req.media.file == null) {
            soon(req);
            respond(cb, cbTs, null, err(400, SOON_TEXT));
            return;
        }
        long fid = req.media.file.id;
        int[] d = DIMS.get(fid);
        JSONObject media = new JSONObject();
        media.put("fid", String.valueOf(fid));
        media.put("w", d != null ? d[0] : 1280);
        media.put("h", d != null ? d[1] : 960);
        JSONObject p = new JSONObject();
        p.put("peer", sp);
        p.put("text", req.message == null ? "" : req.message);
        p.put("rid", String.valueOf(req.random_id));
        p.put("media", media);
        if (req.reply_to instanceof TLRPC.TL_inputReplyToMessage && req.reply_to.reply_to_msg_id > 0) {
            p.put("reply", req.reply_to.reply_to_msg_id);
        }
        JSONObject r = api("send", token, p);
        DIMS.remove(fid);
        finishSend(r, req.random_id, cb, cbTs);
    }

    private static void getFile(String token, TLRPC.TL_upload_getFile req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        if (!(req.location instanceof TLRPC.TL_inputPhotoFileLocation)) {
            respond(cb, cbTs, null, err(400, "FILE_NOT_SUPPORTED"));
            return;
        }
        JSONObject p = new JSONObject();
        p.put("f", String.valueOf(req.location.id));
        p.put("off", req.offset);
        p.put("lim", req.limit);
        JSONObject r = api("file_get", token, p);
        byte[] b = Base64.decode(r.optString("b64", ""), Base64.DEFAULT);
        TLRPC.TL_upload_file f = new TLRPC.TL_upload_file();
        f.type = new TLRPC.TL_storage_fileJpeg();
        f.mtime = (int) (System.currentTimeMillis() / 1000);
        f.bytes = new NativeByteBuffer(Math.max(b.length, 1));
        if (b.length > 0) {
            f.bytes.writeBytes(b);
        }
        f.bytes.position(0);
        respond(cb, cbTs, f, null);
    }

    private static void searchMessages(String token, TLRPC.TL_messages_search req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
        boolean pinned = req.filter instanceof TLRPC.TL_inputMessagesFilterPinned;
        boolean plain = req.filter == null || req.filter instanceof TLRPC.TL_inputMessagesFilterEmpty;
        String q = req.q == null ? "" : req.q.trim();
        if ((pinned || (plain && q.length() > 0)) && req.from_id == null) {
            JSONObject p = new JSONObject();
            long sp = peerOf(req.peer);
            if (sp >= 0) {
                p.put("peer", sp);
            }
            p.put("q", q);
            p.put("limit", req.limit > 0 ? Math.min(req.limit, 100) : 30);
            if (pinned) {
                p.put("pinned", 1);
            }
            JSONObject r = api("search", token, p);
            JSONArray ms = r.optJSONArray("messages");
            long me = myId();
            if (ms != null) {
                for (int i = 0; i < ms.length(); i++) {
                    TLRPC.Message m = mkMessage(ms.getJSONObject(i), me, false);
                    if (req.offset_id > 0 && m.id >= req.offset_id) {
                        continue;
                    }
                    res.messages.add(m);
                }
            }
            addPeople(res.users, res.chats, r);
        }
        res.count = res.messages.size();
        respond(cb, cbTs, res, null);
    }

    private static void pinMessage(String token, TLRPC.TL_messages_updatePinnedMessage req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        long sp = peerOf(req.peer);
        if (sp < 0) {
            soon(req);
            respond(cb, cbTs, null, err(400, SOON_TEXT));
            return;
        }
        JSONObject p = new JSONObject();
        p.put("id", req.id);
        p.put("on", req.unpin ? 0 : 1);
        api("pin", token, p);
        org.telegram.tgnet.tl.TL_update.TL_updatePinnedMessages up = new org.telegram.tgnet.tl.TL_update.TL_updatePinnedMessages();
        up.peer = peerFor(sp);
        up.pinned = !req.unpin;
        up.messages.add(req.id);
        up.pts = MessagesStorage.getInstance(cur()).getLastPtsValue();
        up.pts_count = 0;
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.updates.add(up);
        u.date = (int) (System.currentTimeMillis() / 1000);
        u.seq = 0;
        respond(cb, cbTs, u, null);
    }

    private static void sendReaction(String token, TLRPC.TL_messages_sendReaction req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        long sp = peerOf(req.peer);
        String emoji = "";
        for (TLRPC.Reaction re : req.reaction) {
            if (re instanceof TLRPC.TL_reactionEmoji) {
                emoji = ((TLRPC.TL_reactionEmoji) re).emoticon;
                break;
            }
        }
        if (sp < 0) {
            soon(req);
            respond(cb, cbTs, null, err(400, SOON_TEXT));
            return;
        }
        JSONObject p = new JSONObject();
        p.put("id", req.msg_id);
        p.put("emoji", emoji);
        JSONObject r = api("react", token, p);
        TLRPC.Message m = mkMessage(r.getJSONObject("message"), myId(), false);
        org.telegram.tgnet.tl.TL_update.TL_updateMessageReactions ur = new org.telegram.tgnet.tl.TL_update.TL_updateMessageReactions();
        ur.peer = peerFor(sp);
        ur.msg_id = req.msg_id;
        ur.reactions = m.reactions != null ? m.reactions : new TLRPC.TL_messageReactions();
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.updates.add(ur);
        u.date = (int) (System.currentTimeMillis() / 1000);
        u.seq = 0;
        respond(cb, cbTs, u, null);
    }

    /** asks our own server's AI helper; mode = translate | summarize | rewrite */
    private static String aiCall(String token, String mode, String text, String lang, String style) throws Exception {
        JSONObject p = new JSONObject();
        p.put("mode", mode);
        p.put("text", text);
        if (lang != null) {
            p.put("lang", lang);
        }
        if (style != null) {
            p.put("style", style);
        }
        p.put("op", "ai");
        p.put("token", token);
        return MetagramApi.call(p, 45000).optString("text", "");
    }

    private static TLRPC.TL_textWithEntities twe(String t) {
        TLRPC.TL_textWithEntities x = new TLRPC.TL_textWithEntities();
        x.text = t;
        return x;
    }

    private static String messageText(String token, int id) throws Exception {
        JSONObject p = new JSONObject();
        JSONArray ids = new JSONArray();
        ids.put(id);
        p.put("ids", ids);
        JSONArray ms = api("get", token, p).optJSONArray("messages");
        if (ms == null || ms.length() == 0) {
            return "";
        }
        return ms.getJSONObject(0).optString("text", "");
    }

    private static void aiTranslate(String token, TLRPC.TL_messages_translateText req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        TLRPC.TL_messages_translateResult res = new TLRPC.TL_messages_translateResult();
        String lang = req.to_lang == null || req.to_lang.length() == 0 ? "fa" : req.to_lang;
        if (!req.text.isEmpty()) {
            for (TLRPC.TL_textWithEntities t : req.text) {
                res.result.add(twe(aiCall(token, "translate", t.text, lang, null)));
            }
        } else {
            for (Integer id : req.id) {
                String t = messageText(token, id);
                res.result.add(twe(t.length() == 0 ? "" : aiCall(token, "translate", t, lang, null)));
            }
        }
        respond(cb, cbTs, res, null);
    }

    private static void aiSummarize(String token, TLRPC.TL_messages_summarizeText req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        String t = messageText(token, req.id);
        if (t.length() == 0) {
            respond(cb, cbTs, null, err(400, "MESSAGE_ID_INVALID"));
            return;
        }
        respond(cb, cbTs, twe(aiCall(token, "summarize", t, null, null)), null);
    }

    private static void aiCompose(String token, TLRPC.TL_messages_composeMessageWithAI req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        String t = req.text == null ? "" : req.text.text;
        String out;
        if (req.translate_to_lang != null && req.translate_to_lang.length() > 0) {
            out = aiCall(token, "translate", t, req.translate_to_lang, null);
        } else {
            out = aiCall(token, "rewrite", t, null, req.proofread || req.tone == null ? "fix" : "friendly");
        }
        TLRPC.TL_composedMessageWithAI res = new TLRPC.TL_composedMessageWithAI();
        res.result_text = twe(out);
        respond(cb, cbTs, res, null);
    }

    private static JSONObject api(String op, String token, JSONObject extra) throws Exception {
        JSONObject b = extra != null ? extra : new JSONObject();
        b.put("op", op);
        b.put("token", token);
        return MetagramApi.call(b);
    }

    private static TLRPC.TL_error err(int code, String text) {
        TLRPC.TL_error e = new TLRPC.TL_error();
        e.code = code;
        e.text = text;
        return e;
    }

    private static void respond(final RequestDelegate cb, final RequestDelegateTimestamp cbTs, final TLObject resp, final TLRPC.TL_error error) {
        Utilities.stageQueue.postRunnable(() -> {
            try {
                if (cb != null) {
                    cb.run(resp, error);
                } else if (cbTs != null) {
                    cbTs.run(resp, error, System.currentTimeMillis());
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    private static void soon(TLObject req) {
        String n = req.getClass().getSimpleName();
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("METAGRAM unhandled request: " + n);
        }
        if (LOUD.matcher(n).find()) {
            showSoon();
        }
    }

    public static void showSoon() {
        long now = System.currentTimeMillis();
        if (now - lastSoonToast < 2500) {
            return;
        }
        lastSoonToast = now;
        AndroidUtilities.runOnUIThread(() -> {
            try {
                Toast.makeText(ApplicationLoader.applicationContext, "به‌زودی", Toast.LENGTH_SHORT).show();
            } catch (Throwable ignore) {
            }
        });
    }

    // ---------------------------------------------------------------- live updates (long polling)

    private static synchronized void startPolling(final int account) {
        final Poll ps = poll(account);
        if (ps.run && ps.thread != null && ps.thread.isAlive()) {
            return;
        }
        ps.run = true;
        final int myGen = ++ps.gen;
        ps.thread = new Thread(() -> {
            CUR.set(account);
            int failures = 0;
            if (ps.ev < 0) {
                ps.ev = prefs().getInt(k("evcur"), -1); // catch up on edits/deletes made while the app was closed
            }
            while (ps.run && ps.gen == myGen) {
                try {
                    String token = getToken();
                    if (token == null) {
                        break;
                    }
                    int since = Math.max(MessagesStorage.getInstance(account).getLastPtsValue(), ps.localSeen);
                    JSONObject b = new JSONObject();
                    b.put("op", "poll");
                    b.put("token", token);
                    b.put("since", since);
                    b.put("wait", MetagramConfig.POLL_WAIT_SECONDS);
                    b.put("fg", ApplicationLoader.mainInterfacePaused ? 0 : 1);
                    if (ps.ev >= 0) {
                        b.put("ev", ps.ev);
                    }
                    if (ps.eph >= 0) {
                        b.put("eph", ps.eph);
                    }
                    JSONObject r = MetagramApi.call(b, (MetagramConfig.POLL_WAIT_SECONDS + 15) * 1000);
                    failures = 0;
                    if (ps.gen != myGen) {
                        break; // signed out (or re-signed in) while waiting: this thread is obsolete
                    }
                    ps.ev = r.optInt("evmax", ps.ev);
                    if (ps.ev >= 0) {
                        prefs().edit().putInt(k("evcur"), ps.ev).apply();
                    }
                    ps.eph = r.optInt("ephmax", ps.eph);
                    applyLive(account, ps, r);
                    JSONArray ms = r.optJSONArray("messages");
                    if (ms != null && ms.length() > 0) {
                        ps.localSeen = Math.max(ps.localSeen, r.optInt("last"));
                        // small delay so a reply to our own send is processed first
                        Utilities.stageQueue.postRunnable(() ->
                                AccountInstance.getInstance(account).getMessagesController().getDifference(), 700);
                        Thread.sleep(800);
                    }
                } catch (MetagramApi.ApiException e) {
                    if ("AUTH".equals(e.code)) {
                        sessionKilled(account);
                        break;
                    }
                    failures++;
                    sleepQuiet(Math.min(30000, 3000 * failures));
                } catch (Throwable e) {
                    failures++;
                    sleepQuiet(Math.min(30000, 3000 * failures));
                }
            }
        }, "MetagramPoll" + account);
        ps.thread.setDaemon(true);
        ps.thread.start();
    }

    /** Turns edits, deletes, typing, read receipts and online changes from the server into normal Telegram updates. */
    private static void applyLive(final int account, Poll ps, JSONObject r) throws Exception {
        final long me = myId();
        int pts = MessagesStorage.getInstance(account).getLastPtsValue();
        int nowSec = (int) (System.currentTimeMillis() / 1000);
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.date = nowSec;
        u.seq = 0;
        boolean any = false;
        JSONArray evs = r.optJSONArray("evs");
        if (evs != null) {
            org.telegram.tgnet.tl.TL_update.TL_updateDeleteMessages del = null;
            for (int i = 0; i < evs.length(); i++) {
                JSONObject e = evs.getJSONObject(i);
                if ("edit".equals(e.optString("k"))) {
                    org.telegram.tgnet.tl.TL_update.TL_updateEditMessage ue = new org.telegram.tgnet.tl.TL_update.TL_updateEditMessage();
                    ue.message = mkMessage(e.getJSONObject("m"), me, false);
                    ue.pts = pts;
                    ue.pts_count = 0;
                    u.updates.add(ue);
                    any = true;
                } else if ("react".equals(e.optString("k"))) {
                    TLRPC.TL_message rm = (TLRPC.TL_message) mkMessage(e.getJSONObject("m"), me, false);
                    org.telegram.tgnet.tl.TL_update.TL_updateMessageReactions ur = new org.telegram.tgnet.tl.TL_update.TL_updateMessageReactions();
                    ur.peer = rm.peer_id;
                    ur.msg_id = rm.id;
                    ur.reactions = rm.reactions != null ? rm.reactions : new TLRPC.TL_messageReactions();
                    u.updates.add(ur);
                    any = true;
                } else if ("pin".equals(e.optString("k")) && e.optJSONObject("m") != null) {
                    TLRPC.Message pm = mkMessage(e.getJSONObject("m"), me, false);
                    org.telegram.tgnet.tl.TL_update.TL_updatePinnedMessages up = new org.telegram.tgnet.tl.TL_update.TL_updatePinnedMessages();
                    up.peer = pm.peer_id;
                    up.pinned = e.optInt("on", 1) == 1;
                    up.messages.add(pm.id);
                    up.pts = pts;
                    up.pts_count = 0;
                    u.updates.add(up);
                    any = true;
                } else {
                    if (del == null) {
                        del = new org.telegram.tgnet.tl.TL_update.TL_updateDeleteMessages();
                        del.pts = pts;
                        del.pts_count = 0;
                    }
                    del.messages.add(e.optInt("mid"));
                }
            }
            if (del != null) {
                u.updates.add(del);
                any = true;
            }
        }
        JSONArray eph = r.optJSONArray("eph");
        if (eph != null) {
            for (int i = 0; i < eph.length(); i++) {
                JSONObject e = eph.getJSONObject(i);
                long from = e.optLong("u");
                if ("typing".equals(e.optString("k"))) {
                    if (e.optLong("p") == 0) {
                        org.telegram.tgnet.tl.TL_update.TL_updateChatUserTyping t = new org.telegram.tgnet.tl.TL_update.TL_updateChatUserTyping();
                        t.chat_id = MetagramConfig.GROUP_ID;
                        TLRPC.TL_peerUser pu = new TLRPC.TL_peerUser();
                        pu.user_id = from;
                        t.from_id = pu;
                        t.action = new TLRPC.TL_sendMessageTypingAction();
                        u.updates.add(t);
                    } else {
                        org.telegram.tgnet.tl.TL_update.TL_updateUserTyping t = new org.telegram.tgnet.tl.TL_update.TL_updateUserTyping();
                        t.user_id = from;
                        t.action = new TLRPC.TL_sendMessageTypingAction();
                        u.updates.add(t);
                    }
                    any = true;
                } else if ("read".equals(e.optString("k"))) {
                    org.telegram.tgnet.tl.TL_update.TL_updateReadHistoryOutbox ro = new org.telegram.tgnet.tl.TL_update.TL_updateReadHistoryOutbox();
                    TLRPC.TL_peerUser pu = new TLRPC.TL_peerUser();
                    pu.user_id = from;
                    ro.peer = pu;
                    ro.max_id = e.optInt("max");
                    ro.pts = pts;
                    ro.pts_count = 0;
                    u.updates.add(ro);
                    any = true;
                }
            }
        }
        JSONArray on = r.optJSONArray("online");
        boolean onlineChanged = false;
        if (on != null) {
            java.util.HashSet<Long> now = new java.util.HashSet<>();
            for (int i = 0; i < on.length(); i++) {
                JSONObject o = on.getJSONObject(i);
                long id = o.optLong("id");
                now.add(id);
                if (!ps.online.contains(id)) {
                    org.telegram.tgnet.tl.TL_update.TL_updateUserStatus us = new org.telegram.tgnet.tl.TL_update.TL_updateUserStatus();
                    us.user_id = id;
                    TLRPC.TL_userStatusOnline st = new TLRPC.TL_userStatusOnline();
                    st.expires = nowSec + 90;
                    us.status = st;
                    u.updates.add(us);
                    any = true;
                }
            }
            for (Long id : ps.online) {
                if (!now.contains(id)) {
                    org.telegram.tgnet.tl.TL_update.TL_updateUserStatus us = new org.telegram.tgnet.tl.TL_update.TL_updateUserStatus();
                    us.user_id = id;
                    TLRPC.TL_userStatusOffline st = new TLRPC.TL_userStatusOffline();
                    st.expires = nowSec;
                    us.status = st;
                    u.updates.add(us);
                    any = true;
                }
            }
            onlineChanged = ps.onlineKnown && !now.equals(ps.online);
            ps.online.clear();
            ps.online.addAll(now);
            ps.onlineKnown = true;
        }
        if (any) {
            addPeople(u.users, u.chats, r);
            Utilities.stageQueue.postRunnable(() ->
                    AccountInstance.getInstance(account).getMessagesController().processUpdates(u, false));
        }
        if (onlineChanged) {
            Utilities.stageQueue.postRunnable(() -> AccountInstance.getInstance(account).getContactsController().loadContacts(false, 0));
        }
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignore) {
        }
    }

    // ------------------------------------------------------------------ email login (official Telegram screens)

    /** The official login screens ask for a "phone number"; we feed them an email address instead. */
    public static final boolean EMAIL_LOGIN = true;

    private static final java.util.HashMap<String, String> pendingCodes = new java.util.HashMap<>();

    /** The username typed on the sign-up screen (the official sign-up request has no field for it). */
    public static volatile String pendingUsername = "";

    private static JSONObject deviceInfo() {
        JSONObject d = new JSONObject();
        try {
            d.put("model", (android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL).trim());
            d.put("platform", "Android");
            d.put("system", "Android " + android.os.Build.VERSION.RELEASE);
            d.put("app", "Metagram " + BuildVars.BUILD_VERSION_STRING);
        } catch (Throwable ignore) {
        }
        return d;
    }

    public static boolean isEmail(String s) {
        return s != null && s.indexOf('@') >= 0;
    }

    /** Phone formatting that leaves email addresses alone. */
    public static String fmtPhone(String p) {
        if (isEmail(p)) {
            return p;
        }
        return org.telegram.PhoneFormat.PhoneFormat.getInstance().format(p);
    }

    /** "We sent a code to <email>" text for the code screen; other cases keep the original text. */
    public static String sentText(String number, String original) {
        if (!isEmail(number)) {
            return original;
        }
        String clean = number.replace('\u00A0', ' ');
        if (org.telegram.messenger.LocaleController.isRTL) {
            return "\u06A9\u062F \u06F6 \u0631\u0642\u0645\u06CC \u0631\u0627 \u0628\u0647 \u0627\u06CC\u0645\u06CC\u0644 **" + clean + "** \u0641\u0631\u0633\u062A\u0627\u062F\u06CC\u0645.\n\u0627\u06AF\u0631 \u0646\u06CC\u0627\u0645\u062F\u060C \u067E\u0648\u0634\u0647\u0654 \u0627\u0633\u067E\u0645 \u0631\u0627 \u0647\u0645 \u0646\u06AF\u0627\u0647 \u06A9\u0646\u06CC\u062F.";
        }
        return "We sent a 6-digit code to **" + clean + "**.\nIf it does not arrive, check your spam folder.";
    }

    /** Persian/English message for a server error code (shown by the login screens). */
    public static String loginErrorText(String code) {
        boolean fa = org.telegram.messenger.LocaleController.isRTL;
        if (code == null) {
            code = "";
        }
        switch (code) {
            case "BAD_EMAIL":
                return fa ? "\u0627\u06CC\u0645\u06CC\u0644 \u0645\u0639\u062A\u0628\u0631 \u0646\u06CC\u0633\u062A." : "Invalid email address.";
            case "WAIT":
                return fa ? "\u0686\u0646\u062F \u0644\u062D\u0638\u0647 \u0635\u0628\u0631 \u06A9\u0646\u06CC\u062F \u0648 \u062F\u0648\u0628\u0627\u0631\u0647 \u06A9\u062F \u0628\u06AF\u06CC\u0631\u06CC\u062F." : "Please wait a moment before asking for another code.";
            case "TOO_MANY_CODES":
                return fa ? "\u062A\u0639\u062F\u0627\u062F \u062F\u0631\u062E\u0648\u0627\u0633\u062A\u200C\u0647\u0627 \u0632\u06CC\u0627\u062F \u0634\u062F. \u06CC\u06A9 \u0633\u0627\u0639\u062A \u062F\u06CC\u06AF\u0631 \u0627\u0645\u062A\u062D\u0627\u0646 \u06A9\u0646\u06CC\u062F." : "Too many requests. Try again in an hour.";
            case "FULL":
                return fa ? "\u0638\u0631\u0641\u06CC\u062A \u0633\u0627\u062E\u062A \u062D\u0633\u0627\u0628 \u062C\u062F\u06CC\u062F \u067E\u0631 \u0634\u062F\u0647 \u0627\u0633\u062A." : "No room for new accounts.";
            case "MAIL_NOT_CONFIGURED":
                return fa ? "\u0627\u0631\u0633\u0627\u0644 \u0627\u06CC\u0645\u06CC\u0644 \u0631\u0648\u06CC \u0633\u0631\u0648\u0631 \u0647\u0646\u0648\u0632 \u062A\u0646\u0638\u06CC\u0645 \u0646\u0634\u062F\u0647 \u0627\u0633\u062A." : "Email sending is not set up on the server yet.";
            case "MAIL_FAILED":
                return fa ? "\u0627\u06CC\u0645\u06CC\u0644 \u0641\u0631\u0633\u062A\u0627\u062F\u0647 \u0646\u0634\u062F. \u06A9\u0645\u06CC \u0628\u0639\u062F \u062F\u0648\u0628\u0627\u0631\u0647 \u0627\u0645\u062A\u062D\u0627\u0646 \u06A9\u0646\u06CC\u062F." : "The email could not be sent. Try again shortly.";
            case "USERNAME_INVALID":
                return fa ? "\u0646\u0627\u0645 \u06A9\u0627\u0631\u0628\u0631\u06CC \u0645\u0639\u062A\u0628\u0631 \u0646\u06CC\u0633\u062A. \u06F5 \u062A\u0627 \u06F3\u06F2 \u062D\u0631\u0641 \u0627\u0646\u06AF\u0644\u06CC\u0633\u06CC\u060C \u0639\u062F\u062F \u06CC\u0627 _ \u0648 \u0628\u0627 \u062D\u0631\u0641 \u0634\u0631\u0648\u0639 \u0634\u0648\u062F." : "Invalid username. Use 5-32 letters, digits or _, starting with a letter.";
            case "USERNAME_OCCUPIED":
                return fa ? "\u0627\u06CC\u0646 \u0646\u0627\u0645 \u06A9\u0627\u0631\u0628\u0631\u06CC \u0642\u0628\u0644\u0627\u064B \u06AF\u0631\u0641\u062A\u0647 \u0634\u062F\u0647 \u0627\u0633\u062A." : "This username is already taken.";
            case "EMAIL_OCCUPIED":
                return fa ? "\u0627\u06CC\u0646 \u0627\u06CC\u0645\u06CC\u0644 \u0628\u0631\u0627\u06CC \u062D\u0633\u0627\u0628 \u062F\u06CC\u06AF\u0631\u06CC \u0627\u0633\u062A." : "This email belongs to another account.";
            case "SAME_EMAIL":
                return fa ? "\u0627\u06CC\u0646 \u0647\u0645\u0627\u0646 \u0627\u06CC\u0645\u06CC\u0644 \u0641\u0639\u0644\u06CC \u0634\u0645\u0627 \u0627\u0633\u062A." : "This is already your email.";
            case "NETWORK":
                return fa ? "\u0627\u062A\u0635\u0627\u0644 \u0628\u0647 \u0633\u0631\u0648\u0631 \u0628\u0631\u0642\u0631\u0627\u0631 \u0646\u0634\u062F. \u0627\u06CC\u0646\u062A\u0631\u0646\u062A \u06CC\u0627 \u0641\u06CC\u0644\u062A\u0631\u0634\u06A9\u0646 \u0631\u0627 \u0628\u0631\u0631\u0633\u06CC \u06A9\u0646\u06CC\u062F." : "Could not reach the server. Check your internet or VPN.";
            default:
                return (fa ? "\u062E\u0637\u0627\u06CC \u0633\u0631\u0648\u0631: " : "Server error: ") + code;
        }
    }

    private static void emailCode(String email, RequestDelegate cb, RequestDelegateTimestamp cbTs) {
        try {
            JSONObject b = new JSONObject();
            b.put("op", "code_send");
            b.put("email", email == null ? "" : email.trim().toLowerCase());
            JSONObject r = MetagramApi.call(b);
            TLRPC.TL_auth_sentCode sc = new TLRPC.TL_auth_sentCode();
            TLRPC.TL_auth_sentCodeTypeSms type = new TLRPC.TL_auth_sentCodeTypeSms();
            type.length = 6;
            sc.type = type;
            sc.phone_code_hash = "metagram";
            sc.next_type = new TLRPC.TL_auth_codeTypeSms();
            sc.timeout = r.optInt("wait", 60);
            sc.flags = 2 | 4;
            respond(cb, cbTs, sc, null);
        } catch (MetagramApi.ApiException e) {
            respond(cb, cbTs, null, err(400, loginErrorText(e.code)));
        } catch (Throwable e) {
            FileLog.e(e);
            respond(cb, cbTs, null, err(400, loginErrorText("NETWORK")));
        }
    }

    private static void emailVerify(String email, String code, String first, String last, RequestDelegate cb, RequestDelegateTimestamp cbTs) {
        email = email == null ? "" : email.trim().toLowerCase();
        try {
            JSONObject b = new JSONObject();
            b.put("op", "code_verify");
            b.put("email", email);
            b.put("code", code == null ? "" : code.trim());
            if (first != null && first.length() > 0) {
                b.put("first_name", first);
                b.put("last_name", last == null ? "" : last);
                b.put("username", pendingUsername == null ? "" : pendingUsername.trim());
            }
            b.put("device", deviceInfo());
            JSONObject r = MetagramApi.call(b);
            if (r.optBoolean("need_signup", false)) {
                synchronized (pendingCodes) {
                    pendingCodes.put(email, code);
                }
                respond(cb, cbTs, new TLRPC.TL_auth_authorizationSignUpRequired(), null);
                return;
            }
            synchronized (pendingCodes) {
                pendingCodes.remove(email);
            }
            JSONObject me = r.getJSONObject("me");
            saveSession(r.getString("token"), me.optLong("id"), me.optString("username"));
            TLRPC.TL_auth_authorization a = new TLRPC.TL_auth_authorization();
            a.user = mkUserJson(me, me.optLong("id"));
            respond(cb, cbTs, a, null);
        } catch (MetagramApi.ApiException e) {
            String t;
            if ("CODE_INVALID".equals(e.code)) {
                t = "PHONE_CODE_INVALID";
            } else if ("CODE_EXPIRED".equals(e.code)) {
                t = "PHONE_CODE_EXPIRED";
            } else {
                t = loginErrorText(e.code);
            }
            respond(cb, cbTs, null, err(400, t));
        } catch (Throwable e) {
            FileLog.e(e);
            respond(cb, cbTs, null, err(400, loginErrorText("NETWORK")));
        }
    }

    public static void resumePolling(int account) {
        CUR.set(account);
        if (getToken() != null) {
            startPolling(account);
        }
    }
}
