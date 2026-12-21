package me.hyunseob.droidpod;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Selector matching, as phone_click / phone_type target / find / read_list use it. */
final class SelectorTest {
    static void run() {
        textMatchesTextOrDescription();
        everyKeyMustMatch();
        resIdAndClassShortOrFull();
        regexMatchesAndRejectsBadPatterns();
        catastrophicPatternsAreRejectedAtCompile();
        safePatternsStillCompile();
        regexInputIsCapped();
        runawayRegexIsCut();
        withinString();
        unicodeSpacesCompareAsSpaces();
        blankKeysAreLeftOut();
        readingOrder();
        readingOrderIsTransitive();
        describeNamesKeys();
        booleanFiltersDistinguishFalseFromOmitted();
    }

    private static Selector sel(String text, String desc, String hint, String re, String resId, String cls) {
        return new Selector(text, desc, hint, re, resId, cls, null, null);
    }

    private static void textMatchesTextOrDescription() {
        Selector s = sel("Send", null, null, null, null, null);
        Check.eq(Selector.EXACT, s.match("send", "", "", "", ""), "text: case-insensitive exact");
        Check.eq(Selector.EXACT, s.match("", "SEND", "", "", ""), "text also matches the description");
        Check.eq(Selector.PARTIAL, s.match("Send message", "", "", "", ""), "text: substring is partial");
        Check.eq(Selector.NONE, s.match("Sen", "", "", "", ""), "text: no match");
        Check.eq(Selector.NONE, s.match(null, null, null, null, null), "null fields never match");

        Selector d = sel(null, "Back", null, null, null, null);
        Check.eq(Selector.NONE, d.match("Back", "", "", "", ""), "desc does not look at the text");
        Check.eq(Selector.EXACT, d.match("", "back", "", "", ""), "desc exact");
        Check.eq(Selector.PARTIAL, d.match("", "Navigate back", "", "", ""), "desc partial");

        Selector h = sel(null, null, "Search", null, null, null);
        Check.eq(Selector.EXACT, h.match("", "", "search", "", ""), "hint exact");
        Check.eq(Selector.NONE, h.match("Search", "", "", "", ""), "hint does not look at the text");
    }

    private static void everyKeyMustMatch() {
        Selector s = sel("OK", null, null, null, "confirm", "Button");
        Check.eq(Selector.EXACT, s.match("OK", "", "", "com.app:id/confirm", "android.widget.Button"), "all keys");
        Check.eq(Selector.NONE, s.match("OK", "", "", "com.app:id/cancel", "android.widget.Button"), "res_id differs");
        Check.eq(Selector.NONE, s.match("OK", "", "", "com.app:id/confirm", "android.widget.TextView"), "class differs");
        Check.eq(Selector.PARTIAL, s.match("OK now", "", "", "com.app:id/confirm", "android.widget.Button"),
                "one partial key makes the match partial");
        Check.that(sel(null, null, null, null, null, null).isEmpty(), "no keys: empty");
        Check.that(new Selector(null, null, null, null, null, null, Selector.ofString("x"), 1).isEmpty(),
                "within and index alone are still empty");
        Check.that(sel("  ", null, null, null, "#", null).isEmpty(), "blank keys count as absent");
    }

    private static void resIdAndClassShortOrFull() {
        Check.that(sel(null, null, null, null, "send", null).resIdMatches("com.chat:id/send"), "short res_id");
        Check.that(sel(null, null, null, null, "com.chat:id/send", null).resIdMatches("com.chat:id/send"), "full res_id");
        Check.that(sel(null, null, null, null, "#send", null).resIdMatches("com.chat:id/send"), "#res_id");
        Check.that(!sel(null, null, null, null, "sen", null).resIdMatches("com.chat:id/send"), "res_id is not a substring match");
        Check.that(!sel(null, null, null, null, "send", null).resIdMatches(""), "no res_id on the node");
        Check.that(sel(null, null, null, null, null, "edittext").classMatches("android.widget.EditText"), "short class, any case");
        Check.that(sel(null, null, null, null, null, "android.widget.EditText").classMatches("android.widget.EditText"), "full class");
        Check.that(sel(null, null, null, null, null, "Inner").classMatches("com.app.Outer$Inner"), "nested class");
        Check.that(sel(null, null, null, null, null, "RadialTimePickerView$RadialPickerTouchHelper")
                .classMatches("android.widget.RadialTimePickerView$RadialPickerTouchHelper"),
                "nested class as the tree shows it (Outer$Inner)");
        Check.that(sel(null, null, null, null, null, "radialtimepickerview$radialpickertouchhelper")
                .classMatches("android.widget.RadialTimePickerView$RadialPickerTouchHelper"), "Outer$Inner, any case");
        Check.that(!sel(null, null, null, null, null, "RadialTimePickerView")
                .classMatches("android.widget.RadialTimePickerView$RadialPickerTouchHelper"), "the outer class alone does not match");
        Check.that(!sel(null, null, null, null, null, "Edit").classMatches("android.widget.EditText"), "class is not a substring match");
    }

    private static void regexMatchesAndRejectsBadPatterns() {
        Selector s = sel(null, null, null, "Total: [0-9,]+ won", null, null);
        Check.eq(Selector.EXACT, s.match("Total: 12,300 won", "", "", "", ""), "regex finds in text");
        Check.eq(Selector.EXACT, s.match("", "Total: 9 won", "", "", ""), "regex finds in desc");
        Check.eq(Selector.NONE, s.match("Total: free", "", "", "", ""), "regex no match");
        Check.eq(Selector.NONE, sel("Total", null, null, "^x$", null, null).match("Total", "", "", "", ""),
                "regex and text must both match");
        boolean threw = false;
        try {
            sel(null, null, null, "([a-z", null, null);
        } catch (Selector.InvalidRegex e) {
            threw = true;
        }
        Check.that(threw, "a bad pattern is invalid_regex");
        threw = false;
        char[] big = new char[Selector.MAX_REGEX_CHARS + 1];
        Arrays.fill(big, 'a');
        try {
            sel(null, null, null, new String(big), null, null);
        } catch (Selector.InvalidRegex e) {
            threw = true;
        }
        Check.that(threw, "an overlong pattern is invalid_regex");
    }

    private static boolean rejected(String re) {
        try {
            Selector.compile(re);
            return false;
        } catch (Selector.InvalidRegex e) {
            return true;
        }
    }

    /**
     * Android's Matcher copies its input with toString() and never reads it
     * through TimedChars, so a pattern that can backtrack badly must never
     * get to run there: compile() refuses it up front.
     */
    private static void catastrophicPatternsAreRejectedAtCompile() {
        String[] bad = {
            "(.*?a){30}x", "(a+)+$", "(a|aa)+$", "(\\w+)*", "(a*)*b", "(?:a+)+", "((a+))+", "(a|b)*c",
            "(a?)+", "((a|b)c)+", "(x+x+)+y", "(\\d+,){3}",
            "(a)\\1", "(?<n>a)\\k<n>", "\\9",
            "(?=a)b", "(?!a)b", "(?<=a)b", "(?<!a)b",
            "a{21}", "a{0,100}", ".{1,50}", "a{25,}",
            ".*.*.*x", "a+b+c+", "\\s*(\\d+)\\s*won",
            "(?x)a b", "(?ix:a)",
            "a|b|c|d|e|f|g|h|i|j|k|l|m|n|o|p|q|r|s|t|u|v",
            "((((((a))))))",
        };
        for (String re : bad) Check.that(rejected(re), "rejected at compile: " + re);
        // And through the selector, as the tools see it.
        boolean threw = false;
        try {
            sel(null, null, null, "(a+)+$", null, null);
        } catch (Selector.InvalidRegex e) {
            threw = true;
        }
        Check.that(threw, "a selector with (a+)+$ is invalid_regex");
    }

    private static void safePatternsStillCompile() {
        String[] good = {
            "Total: [0-9,]+ won", "^\\d{4}-\\d{2}-\\d{2}$", "(?i)send", "(?i:ok|cancel)", "(\\d+) items",
            "\\p{L}+ \\d+", "[a-z]{1,20}", "(ab)?c*", "a++b", "\\Q(a+)+\\E", "[(+*]+", "(?<amount>\\d+)원",
            "\\$\\d+\\.\\d{2}", "(foo|bar) baz",
        };
        for (String re : good) Check.that(!rejected(re), "still compiles: " + re);
        Check.eq(Selector.EXACT, sel(null, null, null, "\\Q(a+)+\\E", null, null).match("x(a+)+y", "", "", "", ""),
                "quoted text is literal");
    }

    private static void regexInputIsCapped() {
        char[] cs = new char[Selector.MAX_REGEX_INPUT + 50];
        Arrays.fill(cs, 'a');
        String longText = new String(cs) + "TAIL";
        Selector tail = sel(null, null, null, "TAIL", null, null);
        Check.eq(Selector.NONE, tail.match(longText, "", "", "", ""), "text past the input cap is not searched");
        Selector head = sel(null, null, null, "^a+", null, null);
        Check.eq(Selector.EXACT, head.match(longText, "", "", "", ""), "the start of a long text still matches");
    }

    /** A second line on a desktop JVM: a pattern that got past compile() still runs into the clock. */
    private static void runawayRegexIsCut() {
        // The JDK memoizes simple nested loops such as (a+)+$; this one it cannot.
        java.util.regex.Pattern raw = java.util.regex.Pattern.compile("(.*?a){30}x");
        char[] cs = new char[60];
        Arrays.fill(cs, 'a');
        String evil = new String(cs) + "!";
        long t0 = System.nanoTime();
        boolean timedOut = false;
        try {
            Selector.find(raw, evil);
        } catch (Selector.RegexTimeout e) {
            timedOut = true;
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        Check.that(timedOut, "catastrophic backtracking runs into the clock");
        Check.that(ms < 2000, "and stops quickly (" + ms + "ms)");
    }

    private static void unicodeSpacesCompareAsSpaces() {
        Selector s = sel("\uc624\uc804 7:45", null, null, null, null, null);
        Check.eq(Selector.EXACT, s.match("\uc624\uc804\u200a7:45", "", "", "", ""), "hair space");
        Check.eq(Selector.EXACT, s.match("\uc624\uc804\u202f7:45", "", "", "", ""), "narrow no-break space");
        Check.eq(Selector.EXACT, s.match("\uc624\uc804\u00a0 7:45", "", "", "", ""), "a run of spaces is one");
        Check.eq(Selector.PARTIAL, s.match("\uc54c\ub78c \uc624\uc804\u20097:45", "", "", "", ""), "thin space, substring");
        Check.eq(Selector.EXACT, sel("7:45\u3000AM", null, null, null, null, null).match("7:45 am", "", "", "", ""),
                "ideographic space in the selector");
        Check.eq(Selector.EXACT, sel(null, "Wi-Fi on", null, null, null, null).match("", "Wi-Fi\u00a0on", "", "", ""), "desc");
        Check.eq(Selector.EXACT, sel(null, null, "Search apps", null, null, null).match("", "", "Search\u2007apps", "", ""), "hint");
        Check.eq(Selector.NONE, s.match("\uc624\uc8047:45", "", "", "", ""), "a missing space is not a space");
        // text_regex sees the text as it is.
        Check.eq(Selector.NONE, sel(null, null, null, "\uc804 7", null, null).match("\uc624\uc804\u200a7:45", "", "", "", ""),
                "regex is not normalized");
        Check.eq("a b", Selector.norm(" A\u00a0\u2009 b "), "norm trims and collapses");
    }

    private static void blankKeysAreLeftOut() {
        String[] blanks = {"\u0000", "\u0085", "\u00a0", " \u200a ", "\u200b", "\u200c\u200d", "\u2060\ufeff", "\u3000\u2009", "\t\n"};
        for (String b : blanks) {
            Check.that(Selector.blank(b), "blank: " + escape(b));
            Check.that(sel(b, b, b, null, null, null).isEmpty(), "a selector of blanks is empty: " + escape(b));
            Check.that(Selector.ofString(b).isEmpty(), "within of blanks is empty: " + escape(b));
            Selector withId = sel(b, null, null, null, "send", null);
            Check.that(withId.text == null && !withId.isEmpty(), "a blank text beside a res_id is left out: " + escape(b));
        }
        Check.that(Selector.blank(null) && Selector.blank(""), "null and empty are blank");
        Check.that(!Selector.blank("\u00a0a\u200b"), "a visible character is not blank");
        Check.that(!Selector.blank("\ud83d\udc4d"), "an emoji is not blank");
        Check.eq(Selector.EXACT, sel("\u00a0OK\u200b", null, null, null, null, null).match("OK", "", "", "", ""),
                "a key with a visible character keeps it");
    }

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) sb.append(String.format("\\u%04x", (int) c));
        return sb.toString();
    }

    private static void withinString() {
        Selector w = Selector.ofString("#list");
        Check.eq("list", w.resId, "#name is a res_id");
        Check.that(Selector.ofString("#").isEmpty(), "a prefix needs an id");
        Check.eq("#", Selector.ofString("##").resId, "a literal hash is an id");
        Check.eq("#list", Selector.ofString("##list").resId, "strip only one prefix");
        Check.eq(null, w.text, "and not a text");
        Selector t = Selector.ofString("Recent orders");
        Check.eq("Recent orders", t.text, "anything else is a text");
    }

    private static List<int[]> ordered(List<int[]> nodes) {
        int[] left = new int[nodes.size()];
        int[] top = new int[nodes.size()];
        for (int k = 0; k < nodes.size(); k++) {
            left[k] = nodes.get(k)[0];
            top[k] = nodes.get(k)[1];
        }
        List<int[]> out = new ArrayList<>();
        for (int idx : Selector.readingOrder(left, top)) out.add(nodes.get(idx));
        return out;
    }

    private static void readingOrder() {
        // {left, top}
        List<int[]> nodes = new ArrayList<>(Arrays.asList(
                new int[] {500, 300}, new int[] {0, 900}, new int[] {10, 303}, new int[] {0, 100}));
        Check.eq("0,100 10,303 500,300 0,900", str(ordered(nodes)), "top to bottom, a row left to right");
    }

    /**
     * "Tops within 8 px are one row" is not transitive: (10,6) is level with
     * both (20,0) and (0,12), which are not level with each other. A
     * comparator built on it breaks TimSort ("Comparison method violates its
     * general contract") and gives an order that depends on the input. The
     * rows are formed first instead, so every permutation of the same boxes
     * reads the same.
     */
    private static void readingOrderIsTransitive() {
        List<int[]> tricky = new ArrayList<>(Arrays.asList(new int[] {20, 0}, new int[] {10, 6}, new int[] {0, 12}));
        String want = str(ordered(tricky));
        Check.eq("10,6 20,0 0,12", want, "anchored rows: (20,0),(10,6) one row, (0,12) the next");
        java.util.Random rnd = new java.util.Random(42);
        for (int round = 0; round < 200; round++) {
            List<int[]> nodes = new ArrayList<>();
            int count = 3 + rnd.nextInt(60);
            for (int k = 0; k < count; k++) nodes.add(new int[] {rnd.nextInt(400), rnd.nextInt(120)});
            String first = str(ordered(nodes));
            for (int shuffle = 0; shuffle < 5; shuffle++) {
                Collections.shuffle(nodes, rnd);
                if (!first.equals(str(ordered(nodes)))) {
                    Check.that(false, "reading order depends on the input order: " + first);
                    return;
                }
            }
            Check.that(permutation(ordered(nodes).size(), count), "reading order keeps every box");
        }
        // 3 000 boxes on a few pixels: enough for TimSort to notice a bad comparator.
        List<int[]> many = new ArrayList<>();
        for (int k = 0; k < 3000; k++) many.add(new int[] {rnd.nextInt(1000), rnd.nextInt(40)});
        Check.eq(3000, ordered(many).size(), "large input sorts without a contract violation");
    }

    private static boolean permutation(int got, int want) {
        return got == want;
    }

    private static String str(List<int[]> l) {
        StringBuilder sb = new StringBuilder();
        for (int[] a : l) sb.append(sb.length() > 0 ? " " : "").append(a[0]).append(',').append(a[1]);
        return sb.toString();
    }

    private static void describeNamesKeys() {
        Selector s = new Selector("OK", null, null, null, "confirm", null, Selector.ofString("#dialog"), 2);
        Check.eq("text \"OK\" and res_id \"confirm\" within (res_id \"dialog\") index 2", s.describe(), "describe");
        Selector b = new Selector("Install", null, null, null, null, null, Boolean.FALSE, Boolean.TRUE, null, null);
        Check.eq("text \"Install\" and editable false and clickable true", b.describe(), "describe booleans");
    }

    private static void booleanFiltersDistinguishFalseFromOmitted() {
        Selector omitted = new Selector("Weather", null, null, null, null, null, null, null, null, null);
        Selector notEditable = new Selector("Weather", null, null, null, null, null, Boolean.FALSE, null, null, null);
        Selector onlyEditable = new Selector("Weather", null, null, null, null, null, Boolean.TRUE, null, null, null);
        Selector onlyClickable = new Selector("Weather", null, null, null, null, null, null, Boolean.TRUE, null, null);
        Selector notClickable = new Selector("Weather", null, null, null, null, null, null, Boolean.FALSE, null, null);

        Check.that(!new Selector(null, null, null, null, null, null, Boolean.FALSE, null, null, null).isEmpty(),
                "editable:false alone is a valid selector");
        Check.that(!new Selector(null, null, null, null, null, null, null, Boolean.TRUE, null, null).isEmpty(),
                "clickable:true alone is a valid selector");

        // Omitted matches both editable=true and editable=false, clickable=true and clickable=false.
        Check.eq(Selector.EXACT, omitted.match("Weather", "", "", "", "", true, true), "omitted matches editable+clickable");
        Check.eq(Selector.EXACT, omitted.match("Weather", "", "", "", "", false, false), "omitted matches plain");

        // editable:false excludes editable nodes, editable:true requires them.
        Check.eq(Selector.NONE, notEditable.match("Weather", "", "", "", "", true, true), "editable:false rejects editable");
        Check.eq(Selector.EXACT, notEditable.match("Weather", "", "", "", "", false, true), "editable:false matches non-editable");
        Check.eq(Selector.EXACT, onlyEditable.match("Weather", "", "", "", "", true, false), "editable:true matches editable");
        Check.eq(Selector.NONE, onlyEditable.match("Weather", "", "", "", "", false, true), "editable:true rejects non-editable");

        // clickable:false excludes clickable nodes, clickable:true requires them.
        Check.eq(Selector.EXACT, onlyClickable.match("Weather", "", "", "", "", false, true), "clickable:true matches clickable");
        Check.eq(Selector.NONE, onlyClickable.match("Weather", "", "", "", "", false, false), "clickable:true rejects non-clickable");
        Check.eq(Selector.NONE, notClickable.match("Weather", "", "", "", "", false, true), "clickable:false rejects clickable");
        Check.eq(Selector.EXACT, notClickable.match("Weather", "", "", "", "", false, false), "clickable:false matches non-clickable");

        // Lazy clickable supplier is not called when cheaper filters already failed.
        final int[] calls = {0};
        Check.eq(Selector.NONE, onlyClickable.match("Other", "", "", "", "", false, () -> {
            calls[0]++;
            return true;
        }), "text mismatch short-circuits clickable check");
        Check.eq(0, calls[0], "clickable supplier skipped on text mismatch");
    }
}
