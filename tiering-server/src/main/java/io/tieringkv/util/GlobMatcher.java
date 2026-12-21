package io.tieringkv.util;

import java.nio.charset.StandardCharsets;

/**
 * 线性时间、无 ReDoS、二进制安全的 Redis 风格 Glob 匹配器（ADR-0404）：
 * 支持 {@code *}、{@code ?}、{@code \x} 转义与 {@code [abc]/[a-z]/[^a-z]} 字符集，
 * 采用最近星号单锚点回溯算法（最坏 O(N*M)，杜绝正则指数级回溯），并支持预编译缓存。
 */
public final class GlobMatcher {

    private GlobMatcher() {
    }

    /** 预编译 Glob 模式（适用于 PSUBSCRIBE / SCAN / ACL 缓存复用）。 */
    public static final class Compiled {
        private final byte[] patternBytes;
        private final String patternChars;
        private final boolean matchAll;

        private Compiled(String pattern) {
            this.patternChars = pattern;
            this.patternBytes = pattern.getBytes(StandardCharsets.UTF_8);
            boolean allStars = !pattern.isEmpty();
            for (int i = 0; i < pattern.length(); i++) {
                if (pattern.charAt(i) != '*') {
                    allStars = false;
                    break;
                }
            }
            this.matchAll = allStars;
        }

        public boolean matches(byte[] input) {
            if (input == null) {
                return false;
            }
            if (matchAll) {
                return true;
            }
            return GlobMatcher.matches(patternBytes, input);
        }

        public boolean matches(String input) {
            if (input == null) {
                return false;
            }
            if (matchAll) {
                return true;
            }
            return GlobMatcher.matches(patternChars, input);
        }

        public String pattern() {
            return patternChars;
        }
    }

    public static Compiled compile(String pattern) {
        if (pattern == null) {
            throw new IllegalArgumentException("pattern required");
        }
        return new Compiled(pattern);
    }

    public static boolean matches(String pattern, byte[] input) {
        if (pattern == null || input == null) {
            return false;
        }
        if ("*".equals(pattern)) {
            return true;
        }
        return matches(pattern.getBytes(StandardCharsets.UTF_8), input);
    }

    /** 二进制安全字节级匹配（不对非 UTF-8 字节做 U+FFFD 替换）。 */
    public static boolean matches(byte[] pattern, byte[] input) {
        if (pattern == null || input == null) {
            return false;
        }
        int p = 0;
        int s = 0;
        int starP = -1;
        int starS = -1;
        int pLen = pattern.length;
        int sLen = input.length;

        while (s < sLen) {
            if (p < pLen && pattern[p] == (byte) '*') {
                while (p < pLen && pattern[p] == (byte) '*') {
                    p++;
                }
                if (p == pLen) {
                    return true;
                }
                starP = p;
                starS = s;
                continue;
            }
            if (p < pLen) {
                int nextP = matchSingleByte(pattern, p, pLen, input[s]);
                if (nextP >= 0) {
                    p = nextP;
                    s++;
                    continue;
                }
            }
            if (starP != -1) {
                starS++;
                s = starS;
                p = starP;
                continue;
            }
            return false;
        }
        while (p < pLen && pattern[p] == (byte) '*') {
            p++;
        }
        return p == pLen;
    }

    /** 零分配字符级匹配（供 Pub/Sub 频道名等 String 热路径使用）。 */
    public static boolean matches(String pattern, String input) {
        if (pattern == null || input == null) {
            return false;
        }
        int p = 0;
        int s = 0;
        int starP = -1;
        int starS = -1;
        int pLen = pattern.length();
        int sLen = input.length();

        while (s < sLen) {
            if (p < pLen && pattern.charAt(p) == '*') {
                while (p < pLen && pattern.charAt(p) == '*') {
                    p++;
                }
                if (p == pLen) {
                    return true;
                }
                starP = p;
                starS = s;
                continue;
            }
            if (p < pLen) {
                int nextP = matchSingleChar(pattern, p, pLen, input.charAt(s));
                if (nextP >= 0) {
                    p = nextP;
                    s++;
                    continue;
                }
            }
            if (starP != -1) {
                starS++;
                s = starS;
                p = starP;
                continue;
            }
            return false;
        }
        while (p < pLen && pattern.charAt(p) == '*') {
            p++;
        }
        return p == pLen;
    }

    private static int matchSingleByte(byte[] pattern, int p, int pLen, byte target) {
        byte pc = pattern[p];
        if (pc == (byte) '?') {
            return p + 1;
        }
        if (pc == (byte) '\\') {
            if (p + 1 < pLen) {
                return pattern[p + 1] == target ? p + 2 : -1;
            }
            return target == (byte) '\\' ? p + 1 : -1;
        }
        if (pc == (byte) '[') {
            int close = findClosingBracket(pattern, p + 1, pLen);
            if (close < 0) {
                return target == (byte) '[' ? p + 1 : -1;
            }
            int i = p + 1;
            boolean negate = false;
            if (i < close && pattern[i] == (byte) '^') {
                negate = true;
                i++;
            }
            int tv = target & 0xFF;
            boolean matched = false;
            while (i < close) {
                int startVal;
                if (pattern[i] == (byte) '\\' && i + 1 < close) {
                    startVal = pattern[i + 1] & 0xFF;
                    i += 2;
                } else {
                    startVal = pattern[i] & 0xFF;
                    i++;
                }
                if (i + 1 < close && pattern[i] == (byte) '-') {
                    i++; // skip '-'
                    int endVal;
                    if (pattern[i] == (byte) '\\' && i + 1 < close) {
                        endVal = pattern[i + 1] & 0xFF;
                        i += 2;
                    } else {
                        endVal = pattern[i] & 0xFF;
                        i++;
                    }
                    int lo = Math.min(startVal, endVal);
                    int hi = Math.max(startVal, endVal);
                    if (tv >= lo && tv <= hi) {
                        matched = true;
                    }
                } else if (tv == startVal) {
                    matched = true;
                }
            }
            if (negate) {
                matched = !matched;
            }
            return matched ? close + 1 : -1;
        }
        return pc == target ? p + 1 : -1;
    }

    private static int findClosingBracket(byte[] pattern, int from, int pLen) {
        int i = from;
        if (i < pLen && pattern[i] == (byte) '^') {
            i++;
        }
        while (i < pLen) {
            if (pattern[i] == (byte) '\\' && i + 1 < pLen) {
                i += 2;
                continue;
            }
            if (pattern[i] == (byte) ']') {
                return i;
            }
            i++;
        }
        return -1;
    }

    private static int matchSingleChar(String pattern, int p, int pLen, char target) {
        char pc = pattern.charAt(p);
        if (pc == '?') {
            return p + 1;
        }
        if (pc == '\\') {
            if (p + 1 < pLen) {
                return pattern.charAt(p + 1) == target ? p + 2 : -1;
            }
            return target == '\\' ? p + 1 : -1;
        }
        if (pc == '[') {
            int close = findClosingBracket(pattern, p + 1, pLen);
            if (close < 0) {
                return target == '[' ? p + 1 : -1;
            }
            int i = p + 1;
            boolean negate = false;
            if (i < close && pattern.charAt(i) == '^') {
                negate = true;
                i++;
            }
            boolean matched = false;
            while (i < close) {
                char startVal;
                if (pattern.charAt(i) == '\\' && i + 1 < close) {
                    startVal = pattern.charAt(i + 1);
                    i += 2;
                } else {
                    startVal = pattern.charAt(i);
                    i++;
                }
                if (i + 1 < close && pattern.charAt(i) == '-') {
                    i++; // skip '-'
                    char endVal;
                    if (pattern.charAt(i) == '\\' && i + 1 < close) {
                        endVal = pattern.charAt(i + 1);
                        i += 2;
                    } else {
                        endVal = pattern.charAt(i);
                        i++;
                    }
                    char lo = startVal <= endVal ? startVal : endVal;
                    char hi = startVal <= endVal ? endVal : startVal;
                    if (target >= lo && target <= hi) {
                        matched = true;
                    }
                } else if (target == startVal) {
                    matched = true;
                }
            }
            if (negate) {
                matched = !matched;
            }
            return matched ? close + 1 : -1;
        }
        return pc == target ? p + 1 : -1;
    }

    private static int findClosingBracket(String pattern, int from, int pLen) {
        int i = from;
        if (i < pLen && pattern.charAt(i) == '^') {
            i++;
        }
        while (i < pLen) {
            if (pattern.charAt(i) == '\\' && i + 1 < pLen) {
                i += 2;
                continue;
            }
            if (pattern.charAt(i) == ']') {
                return i;
            }
            i++;
        }
        return -1;
    }
}
