package com.zaa.player;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cleans any text before it leaves the phone in a crash report: every link is cut down the same way
 * as in the app's log (no login, password, token or query), and Xtream paths, "user:pass@" and
 * Authorization values are masked even when they turn up without a full link.
 */
public final class CrashScrub {

    private static final Pattern URL = Pattern.compile("(?i)\\b[a-z][a-z0-9+.-]*://[^\\s\"'<>]+");
    private static final Pattern XTREAM = Pattern.compile("/(live|movie|series|timeshift)/[^/\\s]+/[^/\\s]+/");
    private static final Pattern USERINFO = Pattern.compile("(?<![\\w*])[^\\s/:@*]+:[^\\s/@*]+@");
    private static final Pattern SECRETS = Pattern.compile(
            "(?i)\\b(username|password|passwd|pass|token|key|auth|sig|signature|access_token)=[^&\\s]*");
    private static final Pattern AUTH_HEADER = Pattern.compile("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}");

    private CrashScrub() {}

    public static String clean(String text) {
        if (text == null || text.isEmpty()) return text;
        StringBuffer out = new StringBuffer();
        Matcher m = URL.matcher(text);
        while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(AppLog.safe(m.group())));
        m.appendTail(out);
        String s = out.toString();
        s = XTREAM.matcher(s).replaceAll("/$1/***/***/");
        s = USERINFO.matcher(s).replaceAll("***@");
        s = SECRETS.matcher(s).replaceAll("$1=***");
        s = AUTH_HEADER.matcher(s).replaceAll("$1 ***");
        return s;
    }
}
