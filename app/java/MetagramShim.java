package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.widget.Toast;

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

    public static final String SOON_TEXT = "COMING_SOON";
    public static final long SYSTEM_USER_ID = 1000;

    private static final Pattern LOUD = Pattern.compile(
            "^TL_(messages|channels|contacts|account)_(create|edit|delete|forward|sendMedia|sendMultiMedia|sendInlineBotResult|sendReaction|sendVote|invite|join|leave|add|block|unblock|import|updateProfile|updateUsername|checkUsername|setPrivacy|changePhone|sendChangePhone|report|togglePeerTranslations|startBot)");

    private static long lastSoonToast;
    private static Thread pollThread;
    private static volatile boolean pollRun;
    private static volatile int pollAccount;
    private static volatile int localSeen;

    // ---------------------------------------------------------------- storage

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("metagram", Context.MODE_PRIVATE);
    }

    public static String getToken() {
        return prefs().getString("token", null);
    }

    public static void saveSession(String token, long userId, String username) {
        prefs().edit().putString("token", token).putLong("uid", userId).putString("uname", username).apply();
    }

    public static void clearSession() {
        pollRun = false;
        prefs().edit().clear().apply();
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

    public static String phoneText(TLRPC.User u) {
        return u != null && u.username != null ? "@" + u.username : "";
    }

    public static long myId() {
        return prefs().getLong("uid", 0);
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
        Utilities.globalQueue.postRunnable(() -> {
            try {
                dispatch(account, req, cb, cbTs);
            } catch (Throwable e) {
                FileLog.e(e);
                respond(cb, cbTs, null, err(400, "METAGRAM_INTERNAL"));
            }
        });
        return true;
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
            peerDialogs(token, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_getHistory) {
            history(token, (TLRPC.TL_messages_getHistory) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_sendMessage) {
            send(token, (TLRPC.TL_messages_sendMessage) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_getFullChat) {
            fullChat(token, cb, cbTs);
        } else if (req instanceof TLRPC.TL_users_getUsers) {
            users(token, (TLRPC.TL_users_getUsers) req, cb, cbTs);
        } else if (req instanceof TLRPC.TL_messages_readHistory) {
            TLRPC.TL_messages_affectedMessages r = new TLRPC.TL_messages_affectedMessages();
            r.pts = MessagesStorage.getInstance(account).getLastPtsValue();
            r.pts_count = 0;
            respond(cb, cbTs, r, null);
        } else if (req instanceof TLRPC.TL_auth_logOut) {
            clearSession();
            respond(cb, cbTs, new TLRPC.TL_auth_loggedOut(), null);
        } else if (req instanceof org.telegram.tgnet.tl.TL_account.updateStatus
                || req instanceof TLRPC.TL_messages_setTyping) {
            respond(cb, cbTs, new TLRPC.TL_boolTrue(), null);
        } else if (req instanceof TLRPC.TL_contacts_getContacts) {
            TLRPC.TL_contacts_contacts r = new TLRPC.TL_contacts_contacts();
            respond(cb, cbTs, r, null);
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
            fillDialog(token, res.dialogs, res.messages, res.chats, res.users);
        }
        res.count = res.dialogs.size();
        respond(cb, cbTs, res, null);
    }

    private static void peerDialogs(String token, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        TLRPC.TL_messages_peerDialogs res = new TLRPC.TL_messages_peerDialogs();
        fillDialog(token, res.dialogs, res.messages, res.chats, res.users);
        res.state = stateOf(api("state", token, null));
        respond(cb, cbTs, res, null);
    }

    private static void fillDialog(String token, ArrayList<TLRPC.Dialog> dialogs, ArrayList<TLRPC.Message> messages,
                                   ArrayList<TLRPC.Chat> chats, ArrayList<TLRPC.User> users) throws Exception {
        JSONObject p = new JSONObject();
        p.put("limit", 1);
        JSONObject r = api("history", token, p);
        JSONArray ms = r.optJSONArray("messages");
        addPeople(users, chats, r);
        if (ms == null || ms.length() == 0) {
            return;
        }
        TLRPC.Message m = mkMessage(ms.getJSONObject(0), myId(), false);
        messages.add(m);
        TLRPC.TL_dialog d = new TLRPC.TL_dialog();
        d.peer = chatPeer();
        d.id = -MetagramConfig.GROUP_ID;
        d.top_message = m.id;
        d.read_inbox_max_id = m.id;
        d.read_outbox_max_id = m.id;
        d.unread_count = 0;
        d.last_message_date = m.date;
        d.notify_settings = new TLRPC.TL_peerNotifySettings();
        dialogs.add(d);
    }

    private static void history(String token, TLRPC.TL_messages_getHistory req, RequestDelegate cb, RequestDelegateTimestamp cbTs) throws Exception {
        TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
        if (req.peer instanceof TLRPC.TL_inputPeerChat && req.peer.chat_id == MetagramConfig.GROUP_ID) {
            JSONObject p = new JSONObject();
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
        if (!(req.peer instanceof TLRPC.TL_inputPeerChat) || req.peer.chat_id != MetagramConfig.GROUP_ID) {
            soon(req);
            respond(cb, cbTs, null, err(400, SOON_TEXT));
            return;
        }
        JSONObject p = new JSONObject();
        p.put("text", req.message);
        p.put("rid", String.valueOf(req.random_id));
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
        unm.pts_count = 1;
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.updates.add(uid);
        u.updates.add(unm);
        u.date = m.date;
        u.seq = 0;
        addPeople(u.users, u.chats, r);
        respond(cb, cbTs, u, null);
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
        m.peer_id = chatPeer();
        m.date = j.getInt("date");
        m.message = j.optString("text", "");
        m.out = from == me;
        m.media = new TLRPC.TL_messageMediaEmpty();
        m.flags = 256 | 512;
        m.dialog_id = -MetagramConfig.GROUP_ID;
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
                    long id = u.optLong("id");
                    users.add(mkUser(id, u.optString("username"), u.optString("name"), id == me));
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
        if (pollRun && pollThread != null && pollThread.isAlive()) {
            return;
        }
        pollRun = true;
        pollAccount = account;
        pollThread = new Thread(() -> {
            int failures = 0;
            while (pollRun) {
                try {
                    String token = getToken();
                    if (token == null) {
                        break;
                    }
                    int since = Math.max(MessagesStorage.getInstance(pollAccount).getLastPtsValue(), localSeen);
                    JSONObject b = new JSONObject();
                    b.put("op", "poll");
                    b.put("token", token);
                    b.put("since", since);
                    b.put("wait", MetagramConfig.POLL_WAIT_SECONDS);
                    JSONObject r = MetagramApi.call(b, (MetagramConfig.POLL_WAIT_SECONDS + 15) * 1000);
                    failures = 0;
                    JSONArray ms = r.optJSONArray("messages");
                    if (ms != null && ms.length() > 0) {
                        localSeen = Math.max(localSeen, r.optInt("last"));
                        // small delay so a reply to our own send is processed first
                        Utilities.stageQueue.postRunnable(() ->
                                AccountInstance.getInstance(pollAccount).getMessagesController().getDifference(), 700);
                        Thread.sleep(800);
                    }
                } catch (MetagramApi.ApiException e) {
                    failures++;
                    sleepQuiet(Math.min(30000, 3000 * failures));
                } catch (Throwable e) {
                    failures++;
                    sleepQuiet(Math.min(30000, 3000 * failures));
                }
            }
        }, "MetagramPoll");
        pollThread.setDaemon(true);
        pollThread.start();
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
            }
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
            a.user = mkUser(me.optLong("id"), me.optString("username"), me.optString("name"), true);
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
        if (getToken() != null) {
            startPolling(account);
        }
    }
}
