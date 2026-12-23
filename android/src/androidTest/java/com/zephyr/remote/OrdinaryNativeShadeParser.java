package com.zephyr.remote;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Positive-only projection of a bounded synthetic API 34 SystemUI dump. */
final class OrdinaryNativeShadeParser {
    static final int LIMIT = 128 * 1024;
    private static final Pattern KEY = Pattern.compile("0\\|com\\.zephyr\\.remote\\.debug\\|4101\\|null\\|[0-9]{1,10}");
    private static final Pattern END = Pattern.compile("Dump took [0-9]+ms");
    private static final Pattern STATE = Pattern.compile("visibility: ([0-9]+), alpha: [^,]+, translation: [^,]+, entry dismissable: (true|false), mOnUserInteractionCallback null: (true|false), removed: (true|false), expandAnimationRunning: (true|false), privateShowing: (true|false)");
    private static final String TS = "[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}";
    private static final Pattern TIME = Pattern.compile(TS);
    private static final Pattern EVENT = Pattern.compile("(" + TS + ") I NotifCollection: (.+)");
    private static final String STACK = "NotificationStackScrollLayout:";
    private static final String LOG = "BUFFER NotifLog:";

    enum Row { VISIBLE_FLAG_ENTRY_DISMISSIBLE, VISIBLE_FLAG_ENTRY_NOT_DISMISSIBLE, HIDDEN_OR_REMOVED, UNKNOWN }
    enum Seen { SEEN, UNKNOWN }

    static final class Evidence {
        final Row row;
        // Section markers only indicate that each section header was observed.
        final Seen stackSection, logSection, localDismiss, reason2Removal, postAfterRemoval;

        Evidence(Row r, Seen s, Seen l, Seen d, Seen x, Seen p) {
            row = r; stackSection = s; logSection = l;
            localDismiss = d; reason2Removal = x; postAfterRemoval = p;
        }

        String fixed() {
            return "ZE_ZSWIPE2 row=" + row + ";stackSection=" + stackSection + ";logSection=" + logSection
                + ";localDismiss=" + localDismiss
                + ";reason2Removal=" + reason2Removal + ";postAfterRemoval=" + postAfterRemoval;
        }
    }

    static final Evidence UNKNOWN = new Evidence(Row.UNKNOWN, Seen.UNKNOWN, Seen.UNKNOWN, Seen.UNKNOWN, Seen.UNKNOWN, Seen.UNKNOWN);

    static boolean acceptsKey(String key) { return key != null && KEY.matcher(key).matches(); }

    static Evidence parse(String dump, String key, String start, String stop) {
        if (dump.length() > LIMIT || !dump.endsWith("\n") || !acceptsKey(key)
                || !TIME.matcher(start).matches() || !TIME.matcher(stop).matches()
                || !start.substring(0, 5).equals(stop.substring(0, 5)) || start.compareTo(stop) >= 0)
            return UNKNOWN;
        List<String> rows = new ArrayList<>();
        for (String line : dump.split("\n")) {
            String row = line.trim();
            if (!row.isEmpty()) rows.add(row);
        }
        int last = rows.size() - 1;
        if (last < 1 || !END.matcher(rows.get(last)).matches()) return UNKNOWN;
        int stack = singleIndex(rows, STACK);
        int log = singleIndex(rows, LOG);
        Row row = Row.UNKNOWN;
        if (stack >= 0 && (log == -1 || (log > stack))) {
            List<String> block = rows.subList(stack + 1, log < 0 ? last : log);
            int at = singleIndex(block, "Notification: " + key);
            if (at >= 0) {
                Matcher state = null;
                for (int i = at + 1; i < Math.min(at + 4, block.size()); ++i) {
                    if (block.get(i).startsWith("Notification: ")) break;
                    Matcher m = STATE.matcher(block.get(i));
                    if (m.matches()) {
                        if (state != null) { state = null; break; }
                        state = m;
                    }
                }
                if (state != null) {
                    if (!state.group(1).equals("0") || state.group(4).equals("true")) row = Row.HIDDEN_OR_REMOVED;
                    else row = state.group(2).equals("true") ? Row.VISIBLE_FLAG_ENTRY_DISMISSIBLE : Row.VISIBLE_FLAG_ENTRY_NOT_DISMISSIBLE;
                }
            }
        }
        Seen dismissed = Seen.UNKNOWN;
        List<String> removes = new ArrayList<>();
        List<String> posts = new ArrayList<>();
        if (log >= 0) for (String line : rows.subList(log + 1, last)) {
            if (line.startsWith("BUFFER ")) break;
            Matcher event = EVENT.matcher(line);
            if (!event.matches()) continue;
            String ts = event.group(1);
            if (ts.compareTo(start) <= 0 || ts.compareTo(stop) >= 0) continue;
            String eventText = event.group(2);
            if (eventText.equals("DISMISSED " + key)) dismissed = Seen.SEEN;
            else if (eventText.equals("REMOVED " + key + " reason=2:REASON_CANCEL")) removes.add(ts);
            else if (eventText.equals("POSTED " + key)) posts.add(ts);
        }
        Seen repost = Seen.UNKNOWN;
        if (removes.size() == 1) for (String post : posts)
            if (post.compareTo(removes.get(0)) > 0) repost = Seen.SEEN;
        return new Evidence(row, stack >= 0 ? Seen.SEEN : Seen.UNKNOWN, log >= 0 ? Seen.SEEN : Seen.UNKNOWN,
            dismissed, removes.isEmpty() ? Seen.UNKNOWN : Seen.SEEN, repost);
    }

    /** -1 absent, -2 ambiguous. A missing or ambiguous row cannot produce a negative claim. */
    private static int singleIndex(List<String> rows, String wanted) {
        int match = -1;
        for (int i = 0; i < rows.size(); ++i) if (rows.get(i).equals(wanted)) {
            if (match >= 0) return -2;
            match = i;
        }
        return match;
    }
}
