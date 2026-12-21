package me.hyunseob.droidpod;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * A compound selector over what a node shows: every key given must match.
 * It works on plain strings so it runs, and is tested, without Android;
 * {@link PhoneAccessibilityService} feeds it the text a node shows after the
 * usual redaction ({@code ScreenTree.describe}), never the raw text.
 *
 * <p>text, desc and hint match case-insensitively, exactly or as a substring;
 * an exact match ranks above a substring match. text also matches the
 * description, as it always has. text_regex is a Java regular expression
 * searched in the text, then the description; res_id is the short or full
 * resource id and class the short or full class name.
 *
 * <p>A text_regex runs inside the accessibility service, where a runaway
 * match would freeze every tool. On Android, {@code Matcher} copies its
 * input with {@code toString()} and runs it natively, so no clock can stop
 * it there. The defense is therefore static: {@link #compile} refuses every
 * construct that backtracks badly (see {@link #checkSafe}), and
 * {@link #find} looks at no more than {@link #MAX_REGEX_INPUT} characters.
 * {@link TimedChars} stays as a second line on a desktop JVM, which does
 * read through it.
 */
final class Selector {
    static final int NONE = 0;
    static final int PARTIAL = 1;
    static final int EXACT = 2;

    /** Longest regular expression accepted, and the time one match may take. */
    static final int MAX_REGEX_CHARS = 500;
    static final long REGEX_BUDGET_MS = 50;
    /** The most characters of one text a regular expression is matched against. */
    static final int MAX_REGEX_INPUT = 1000;
    /** Limits {@link #checkSafe} enforces. */
    static final int MAX_REGEX_REPEAT = 20;
    static final int MAX_REGEX_UNBOUNDED = 2;
    static final int MAX_REGEX_ALTERNATIONS = 20;
    static final int MAX_REGEX_GROUPS = 20;
    static final int MAX_REGEX_DEPTH = 5;

    final String text;
    final String desc;
    final String hint;
    final String textRegex;
    final String resId;
    final String cls;
    /** Required editable state, or null when not filtered. */
    final Boolean editable;
    /** Required effective clickable state (node or clickable ancestor), or null when not filtered. */
    final Boolean clickable;
    /** The container the target must be inside, or null. */
    final Selector within;
    /** 0-based position among the matches in reading order, or null. */
    final Integer index;

    private final String textLc;
    private final String descLc;
    private final String hintLc;
    private final Pattern regex;

    /** Thrown for a text_regex that is not a valid Java regular expression. */
    static final class InvalidRegex extends IllegalArgumentException {
        InvalidRegex(String message) {
            super(message);
        }
    }

    /** Thrown when a match ran past its time budget (a runaway regular expression). */
    static final class RegexTimeout extends RuntimeException {
        RegexTimeout() {
            super("text_regex took too long to match");
        }
    }

    Selector(String text, String desc, String hint, String textRegex, String resId, String cls,
            Selector within, Integer index) {
        this(text, desc, hint, textRegex, resId, cls, null, null, within, index);
    }

    Selector(String text, String desc, String hint, String textRegex, String resId, String cls,
            Boolean editable, Boolean clickable, Selector within, Integer index) {
        this.text = blankToNull(text);
        this.desc = blankToNull(desc);
        this.hint = blankToNull(hint);
        this.textRegex = textRegex == null || textRegex.isEmpty() ? null : textRegex;
        String rid = blankToNull(resId);
        if (rid != null && rid.startsWith("#")) rid = blankToNull(rid.substring(1));
        this.resId = rid;
        this.cls = blankToNull(cls);
        this.editable = editable;
        this.clickable = clickable;
        this.within = within;
        this.index = index;
        this.textLc = norm(this.text);
        this.descLc = norm(this.desc);
        this.hintLc = norm(this.hint);
        this.regex = compile(this.textRegex);
    }

    /** A within given as a string: "#id" names a resource id, anything else a text. */
    static Selector ofString(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.startsWith("#")) return new Selector(null, null, null, null, t, null, null, null);
        return new Selector(t, null, null, null, null, null, null, null);
    }

    static Pattern compile(String re) {
        if (re == null) return null;
        if (re.length() > MAX_REGEX_CHARS) {
            throw new InvalidRegex("text_regex is longer than " + MAX_REGEX_CHARS + " characters.");
        }
        Pattern p;
        try {
            p = Pattern.compile(re);
        } catch (PatternSyntaxException e) {
            throw new InvalidRegex("text_regex is not a valid regular expression: " + e.getDescription());
        }
        checkSafe(re);
        return p;
    }

    /** Nesting state while {@link #checkSafe} reads a pattern. */
    private static final class Group {
        boolean quantified;
        boolean alternation;
    }

    /**
     * Refuses a pattern that can backtrack for a long time, whatever the text:
     * <ul>
     * <li>backreferences ({@code \1}, {@code \k<name>}) and lookarounds;</li>
     * <li>a repeated group that holds a quantifier or an alternation, such as
     * {@code (a+)+}, {@code (\w+)*}, {@code (.*?a){30}} or {@code (a|aa)+};</li>
     * <li>a repetition count above {@link #MAX_REGEX_REPEAT};</li>
     * <li>more than {@link #MAX_REGEX_UNBOUNDED} unbounded quantifiers
     * ({@code *}, {@code +}, {@code {n,}}) in all, since each one multiplies
     * the work on a text that almost matches;</li>
     * <li>more than {@link #MAX_REGEX_ALTERNATIONS} alternations,
     * {@link #MAX_REGEX_GROUPS} groups or groups nested deeper than
     * {@link #MAX_REGEX_DEPTH}, and the comments flag (x).</li>
     * </ul>
     * With these, and at most {@link #MAX_REGEX_INPUT} characters of text,
     * the worst search stays polynomial and small. The pattern has already
     * compiled, so the syntax itself is valid.
     */
    static void checkSafe(String re) {
        java.util.ArrayDeque<Group> stack = new java.util.ArrayDeque<>();
        Group cur = new Group();
        Group lastGroup = null;
        boolean atom = false;
        int unbounded = 0, alternations = 0, groups = 0;
        int i = 0, n = re.length();
        while (i < n) {
            char c = re.charAt(i);
            switch (c) {
                case '\\': {
                    char d = i + 1 < n ? re.charAt(i + 1) : 0;
                    if (d >= '1' && d <= '9' || d == 'k') {
                        throw new InvalidRegex("text_regex may not use backreferences.");
                    }
                    if (d == 'Q') {
                        int end = re.indexOf("\\E", i + 2);
                        i = end < 0 ? n : end + 2;
                    } else if ((d == 'p' || d == 'P' || d == 'x' || d == 'N') && i + 2 < n && re.charAt(i + 2) == '{') {
                        int end = re.indexOf('}', i + 3);
                        i = end < 0 ? n : end + 1;
                    } else {
                        i += 2;
                    }
                    atom = true;
                    lastGroup = null;
                    continue;
                }
                case '[':
                    i = skipClass(re, i);
                    atom = true;
                    lastGroup = null;
                    continue;
                case '(': {
                    if (re.startsWith("(?=", i) || re.startsWith("(?!", i)
                            || re.startsWith("(?<=", i) || re.startsWith("(?<!", i)) {
                        throw new InvalidRegex("text_regex may not use lookahead or lookbehind.");
                    }
                    int len = 1;
                    if (re.startsWith("(?", i)) {
                        int j = i + 2;
                        while (j < n && (Character.isLetter(re.charAt(j)) || re.charAt(j) == '-')) j++;
                        String flags = re.substring(i + 2, j);
                        if (flags.indexOf('x') >= 0) {
                            throw new InvalidRegex("text_regex may not use the comments flag (x).");
                        }
                        if (j < n && re.charAt(j) == ')') {
                            // (?i): a flag change, not a group.
                            i = j + 1;
                            atom = false;
                            lastGroup = null;
                            continue;
                        }
                        if (re.startsWith("(?<", i)) {
                            int end = re.indexOf('>', i);
                            len = end < 0 ? n - i : end - i + 1;
                        } else {
                            len = j - i + 1; // (?: (?> (?i:
                        }
                    }
                    groups++;
                    stack.push(cur);
                    if (stack.size() > MAX_REGEX_DEPTH) {
                        throw new InvalidRegex("text_regex nests groups too deeply.");
                    }
                    cur = new Group();
                    i += len;
                    atom = false;
                    lastGroup = null;
                    continue;
                }
                case ')': {
                    Group closed = cur;
                    cur = stack.isEmpty() ? new Group() : stack.pop();
                    cur.quantified |= closed.quantified;
                    cur.alternation |= closed.alternation;
                    lastGroup = closed;
                    atom = true;
                    i++;
                    continue;
                }
                case '|':
                    alternations++;
                    cur.alternation = true;
                    atom = false;
                    lastGroup = null;
                    i++;
                    continue;
                case '*':
                case '+':
                case '?':
                case '{': {
                    int max;
                    int end;
                    if (c == '{') {
                        end = re.indexOf('}', i);
                        if (end < 0) {
                            i++;
                            continue;
                        }
                        String[] parts = re.substring(i + 1, end).split(",", -1);
                        int lo = count(parts[0]);
                        int hi = parts.length == 1 ? lo : parts[1].trim().isEmpty() ? -1 : count(parts[1]);
                        if (lo > MAX_REGEX_REPEAT || hi > MAX_REGEX_REPEAT) {
                            throw new InvalidRegex("text_regex repetition counts are limited to " + MAX_REGEX_REPEAT + ".");
                        }
                        max = hi;
                        end++;
                    } else {
                        max = c == '?' ? 1 : -1;
                        end = i + 1;
                    }
                    // A lazy (?) or possessive (+) suffix belongs to this quantifier.
                    if (end < n && (re.charAt(end) == '?' || re.charAt(end) == '+')) end++;
                    if (!atom) {
                        i = end;
                        continue;
                    }
                    boolean repeats = max < 0 || max > 1;
                    if (max < 0 && ++unbounded > MAX_REGEX_UNBOUNDED) {
                        throw new InvalidRegex("text_regex may use at most " + MAX_REGEX_UNBOUNDED
                                + " of *, + or {n,}.");
                    }
                    if (repeats && lastGroup != null && (lastGroup.quantified || lastGroup.alternation)) {
                        throw new InvalidRegex("text_regex may not repeat a group that holds a quantifier or an"
                                + " alternation, such as (a+)+ or (a|b)*.");
                    }
                    cur.quantified = true;
                    atom = false;
                    lastGroup = null;
                    i = end;
                    continue;
                }
                default:
                    atom = c != '^' && c != '$';
                    lastGroup = null;
                    i++;
            }
        }
        if (alternations > MAX_REGEX_ALTERNATIONS) {
            throw new InvalidRegex("text_regex may use at most " + MAX_REGEX_ALTERNATIONS + " alternations.");
        }
        if (groups > MAX_REGEX_GROUPS) {
            throw new InvalidRegex("text_regex may use at most " + MAX_REGEX_GROUPS + " groups.");
        }
    }

    private static int count(String s) {
        String t = s.trim();
        if (t.isEmpty()) return 0;
        if (t.length() > 6) return Integer.MAX_VALUE;
        try {
            return Integer.parseInt(t);
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    /** The index just past the character class that starts at i, nested classes included. */
    private static int skipClass(String re, int i) {
        int depth = 0;
        int n = re.length();
        int j = i;
        while (j < n) {
            char c = re.charAt(j);
            if (c == '\\') {
                j += 2;
                continue;
            }
            if (c == '[') {
                depth++;
                // A ] right after [ or [^ is a literal.
                if (j + 1 < n && re.charAt(j + 1) == '^') j++;
                if (j + 1 < n && re.charAt(j + 1) == ']') j++;
            } else if (c == ']') {
                depth--;
                if (depth == 0) return j + 1;
            }
            j++;
        }
        return n;
    }

    /** True when no key that looks at a node is set (within and index alone select nothing). */
    boolean isEmpty() {
        return text == null && desc == null && hint == null && regex == null && resId == null && cls == null
                && editable == null && clickable == null;
    }

    /**
     * How well a node matches: {@link #NONE}, {@link #PARTIAL} (some key
     * matched only as a substring) or {@link #EXACT}.
     *
     * @param resIdFull the node's full resource id ("pkg:id/name"), or ""
     * @param clsFull the node's full class name, or ""
     */
    int match(String nodeText, String nodeDesc, String nodeHint, String resIdFull, String clsFull) {
        return match(nodeText, nodeDesc, nodeHint, resIdFull, clsFull, false, false);
    }

    int match(String nodeText, String nodeDesc, String nodeHint, String resIdFull, String clsFull,
            boolean nodeEditable, boolean nodeClickable) {
        return match(nodeText, nodeDesc, nodeHint, resIdFull, clsFull, nodeEditable, () -> nodeClickable);
    }

    int match(String nodeText, String nodeDesc, String nodeHint, String resIdFull, String clsFull,
            boolean nodeEditable, BooleanSupplier nodeClickable) {
        if (editable != null && editable.booleanValue() != nodeEditable) return NONE;
        if (resId != null && !resIdMatches(resIdFull)) return NONE;
        if (cls != null && !classMatches(clsFull)) return NONE;
        String t = norm(nz(nodeText));
        String d = norm(nz(nodeDesc));
        int quality = EXACT;
        if (textLc != null) {
            if (t.equals(textLc) || d.equals(textLc)) {
                // exact
            } else if (t.contains(textLc) || d.contains(textLc)) {
                quality = PARTIAL;
            } else {
                return NONE;
            }
        }
        if (descLc != null) {
            if (d.equals(descLc)) {
                // exact
            } else if (d.contains(descLc)) {
                quality = PARTIAL;
            } else {
                return NONE;
            }
        }
        if (hintLc != null) {
            String h = norm(nz(nodeHint));
            if (h.equals(hintLc)) {
                // exact
            } else if (h.contains(hintLc)) {
                quality = PARTIAL;
            } else {
                return NONE;
            }
        }
        if (regex != null && !find(regex, nz(nodeText)) && !find(regex, nz(nodeDesc))) return NONE;
        if (clickable != null && clickable.booleanValue() != nodeClickable.getAsBoolean()) return NONE;
        return quality;
    }

    /** Whether text or desc is matched by the selector's text / text_regex keys (no other keys). */
    boolean textMatches(String nodeText, String nodeDesc) {
        return new Selector(text, desc, null, textRegex, null, null, null, null)
                .match(nodeText, nodeDesc, "", "", "") != NONE;
    }

    boolean resIdMatches(String full) {
        if (resId == null) return true;
        if (full == null || full.isEmpty()) return false;
        return full.equals(resId) || shortResId(full).equals(resId);
    }

    /**
     * The full name, the name after the last '.' ("Outer$Inner", as trees
     * show it) or the name after the last '$' ("Inner"), case-insensitively.
     */
    boolean classMatches(String full) {
        if (cls == null) return true;
        if (full == null || full.isEmpty()) return false;
        if (full.equalsIgnoreCase(cls)) return true;
        String dotted = full.substring(full.lastIndexOf('.') + 1);
        if (dotted.equalsIgnoreCase(cls)) return true;
        return dotted.substring(dotted.lastIndexOf('$') + 1).equalsIgnoreCase(cls);
    }

    /**
     * Searches re in the first {@link #MAX_REGEX_INPUT} characters of s. On
     * a desktop JVM it also gives up after {@link #REGEX_BUDGET_MS}; on
     * Android only {@link #checkSafe} and the length cap bound it.
     */
    static boolean find(Pattern re, String s) {
        if (s.isEmpty()) return re.matcher("").find();
        if (s.length() > MAX_REGEX_INPUT) s = s.substring(0, MAX_REGEX_INPUT);
        Matcher m = re.matcher(new TimedChars(s, System.nanoTime() + REGEX_BUDGET_MS * 1_000_000L));
        return m.find();
    }

    /** "text \"OK\" and res_id \"send\"", for messages. Never holds node text. */
    String describe() {
        StringBuilder sb = new StringBuilder();
        add(sb, "text", text);
        add(sb, "desc", desc);
        add(sb, "hint", hint);
        add(sb, "text_regex", textRegex);
        add(sb, "res_id", resId);
        add(sb, "class", cls);
        addBool(sb, "editable", editable);
        addBool(sb, "clickable", clickable);
        if (within != null) sb.append(sb.length() > 0 ? " " : "").append("within (").append(within.describe()).append(")");
        if (index != null) sb.append(sb.length() > 0 ? " " : "").append("index ").append(index);
        return sb.toString();
    }

    private static void add(StringBuilder sb, String key, String v) {
        if (v == null) return;
        if (sb.length() > 0) sb.append(" and ");
        String shown = v.length() > 60 ? v.substring(0, 60) + "…" : v;
        sb.append(key).append(" \"").append(shown).append('"');
    }

    private static void addBool(StringBuilder sb, String key, Boolean v) {
        if (v == null) return;
        if (sb.length() > 0) sb.append(" and ");
        sb.append(key).append(' ').append(v);
    }

    /**
     * Reading order of boxes given by their left and top edges: the indexes
     * of the boxes, top to bottom and a row left to right. Rows are formed
     * first: sorted by top, a box joins the current row while its top is
     * within {@link #ROW_TOLERANCE_PX} of the row's first box, and starts a
     * new row otherwise. Each row is then sorted by left. Every comparison is
     * a plain total order, so the result does not depend on the input order
     * and no sort ever sees an intransitive comparator (which "tops within 8
     * px are equal" would be: (20,0), (10,6), (0,12)).
     */
    static int[] readingOrder(int[] left, int[] top) {
        int n = left.length;
        Integer[] byTop = new Integer[n];
        for (int k = 0; k < n; k++) byTop[k] = k;
        Arrays.sort(byTop, (a, b) -> {
            int c = Integer.compare(top[a], top[b]);
            if (c != 0) return c;
            c = Integer.compare(left[a], left[b]);
            return c != 0 ? c : Integer.compare(a, b);
        });
        int[] out = new int[n];
        int o = 0;
        int k = 0;
        while (k < n) {
            int rowTop = top[byTop[k]];
            List<Integer> row = new ArrayList<>();
            while (k < n && top[byTop[k]] - rowTop <= ROW_TOLERANCE_PX) row.add(byTop[k++]);
            Collections.sort(row, (a, b) -> {
                int c = Integer.compare(left[a], left[b]);
                if (c != 0) return c;
                c = Integer.compare(top[a], top[b]);
                return c != 0 ? c : Integer.compare(a, b);
            });
            for (int idx : row) out[o++] = idx;
        }
        return out;
    }

    static final int ROW_TOLERANCE_PX = 8;

    static String shortResId(String full) {
        if (full == null) return "";
        int i = full.indexOf(":id/");
        return i >= 0 ? full.substring(i + 4) : full;
    }

    static String shortClass(String full) {
        if (full == null) return "";
        int i = Math.max(full.lastIndexOf('.'), full.lastIndexOf('$'));
        return i >= 0 ? full.substring(i + 1) : full;
    }

    private static String blankToNull(String s) {
        if (s == null || blank(s)) return null;
        return s.trim();
    }

    /**
     * Whether s shows nothing: empty, or only spaces of any kind (NBSP, hair
     * space, ...) and zero-width characters. norm turns such a string into
     * "", which as a query would match every text, so it is never a key.
     */
    static boolean blank(String s) {
        if (s == null) return true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= ' ' || c == '\u0085' || Character.isSpaceChar(c) || Character.isWhitespace(c)) continue;
            if (c == '\u200B' || c == '\u200C' || c == '\u200D' || c == '\u2060' || c == '\uFEFF') continue;
            return false;
        }
        return true;
    }

    private static String lower(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }

    /**
     * Lower case with every run of Unicode spaces (no-break, thin, hair,
     * narrow, ideographic, tabs, line breaks) turned into one ASCII space and
     * the ends trimmed, so "7:45 AM" written with a narrow no-break space
     * compares equal to "7:45 AM". Only text,
     * desc and hint comparisons use it; text_regex sees the text as it is.
     */
    static String norm(String s) {
        if (s == null) return null;
        StringBuilder sb = null;
        boolean space = false;
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            boolean ws = Character.isSpaceChar(c) || Character.isWhitespace(c) || c == '\u200B' || c == '\uFEFF';
            if (ws) {
                if (sb == null) {
                    sb = new StringBuilder(n);
                    sb.append(s, 0, i);
                }
                space = true;
                continue;
            }
            if (sb != null) {
                if (space && sb.length() > 0) sb.append(' ');
                sb.append(c);
            }
            space = false;
        }
        String out = sb == null ? s : sb.toString();
        return out.toLowerCase(Locale.ROOT);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /**
     * A CharSequence that stops a regular expression once its time is up: the
     * engine reads every character through charAt, so a pattern that
     * backtracks without end runs into the clock instead of hanging the
     * accessibility service.
     */
    static final class TimedChars implements CharSequence {
        private final String s;
        private final long deadlineNanos;
        private int reads;

        TimedChars(String s, long deadlineNanos) {
            this.s = s;
            this.deadlineNanos = deadlineNanos;
        }

        @Override
        public char charAt(int i) {
            if ((++reads & 0x3ff) == 0 && System.nanoTime() > deadlineNanos) throw new RegexTimeout();
            return s.charAt(i);
        }

        @Override
        public int length() {
            return s.length();
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new TimedChars(s.substring(start, end), deadlineNanos);
        }

        @Override
        public String toString() {
            return s;
        }
    }
}
