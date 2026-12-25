package org.telegram.messenger;

/** Metagram settings. SERVER_URL is replaced at build time by apply_patch.py. */
public class MetagramConfig {
    public static final String SERVER_URL = "__METAGRAM_SERVER_URL__";
    public static final long GROUP_ID = 7000001;
    public static final int POLL_WAIT_SECONDS = 20;
    public static final String APP_NAME = "متاگرام";
}
