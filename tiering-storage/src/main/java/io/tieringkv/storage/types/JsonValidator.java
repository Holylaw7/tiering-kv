package io.tieringkv.storage.types;

/**
 * JSON 最小结构校验与元素计数（ADR-0320 + v7.3.3 M2-P1-15）：
 * 迭代式栈解析（杜绝深嵌套 StackOverflowError），校验括号/引号配对与尾随内容，
 * 同时统计数组元素与对象成员总数以配合 {@link CodecBounds} 写上限守卫。
 */
public final class JsonValidator {

    public static final int DEFAULT_MAX_DEPTH = 512;

    private JsonValidator() {
    }

    public static void validate(String json) {
        validateAndCountElements(json);
    }

    /** 校验 JSON 结构并返回逻辑元素数（单层 N 元素数组返回 N，空容器/顶层标量返回 1）。 */
    public static int validateAndCountElements(String json) {
        if (json == null) {
            throw new IllegalArgumentException("json required");
        }
        int length = json.length();
        int cursor = skipWhitespace(json, 0, length);
        if (cursor >= length) {
            throw new IllegalArgumentException("empty json");
        }
        int[] containerCount = {0};
        cursor = parseIterative(json, cursor, length, containerCount);
        cursor = skipWhitespace(json, cursor, length);
        if (cursor != length) {
            throw new IllegalArgumentException(
                    "trailing content after json value");
        }
        return Math.max(1, containerCount[0]);
    }

    private static int parseIterative(String json, int start, int length, int[] elementCounter) {
        char first = json.charAt(start);
        if (first != '{' && first != '[') {
            if (first == '"') {
                return parseString(json, start, length);
            }
            return parseLiteral(json, start, length);
        }
        char[] closeStack = new char[DEFAULT_MAX_DEPTH];
        boolean[] hasContent = new boolean[DEFAULT_MAX_DEPTH];
        int top = 0;
        closeStack[top] = first == '{' ? '}' : ']';
        hasContent[top] = false;
        int cursor = start + 1;

        while (cursor < length) {
            char c = json.charAt(cursor);
            if (isWhitespace(c)) {
                cursor++;
                continue;
            }
            if (c == closeStack[top]) {
                if (hasContent[top]) {
                    elementCounter[0] = saturatedIncrement(elementCounter[0]);
                }
                cursor++;
                top--;
                if (top < 0) {
                    return cursor;
                }
                continue;
            }
            if (c == ',') {
                if (hasContent[top]) {
                    elementCounter[0] = saturatedIncrement(elementCounter[0]);
                }
                hasContent[top] = false;
                cursor++;
                continue;
            }
            if (c == ':') {
                cursor++;
                continue;
            }
            hasContent[top] = true;
            if (c == '"') {
                cursor = parseString(json, cursor, length);
            } else if (c == '{' || c == '[') {
                if (top + 1 >= DEFAULT_MAX_DEPTH) {
                    throw new IllegalArgumentException("json max nesting depth exceeded");
                }
                top++;
                closeStack[top] = c == '{' ? '}' : ']';
                hasContent[top] = false;
                cursor++;
            } else if (c == '}' || c == ']') {
                throw new IllegalArgumentException("mismatched closing delimiter '" + c + "'");
            } else {
                cursor = parseLiteral(json, cursor, length);
            }
        }
        char expectedOpen = closeStack[top] == '}' ? '{' : '[';
        throw new IllegalArgumentException("unclosed container '" + expectedOpen + "'");
    }

    private static int saturatedIncrement(int current) {
        return current == Integer.MAX_VALUE ? Integer.MAX_VALUE : current + 1;
    }

    private static int parseString(String json, int index, int length) {
        int cursor = index + 1;
        while (cursor < length) {
            char c = json.charAt(cursor);
            if (c == '\\') {
                if (cursor + 1 >= length) {
                    throw new IllegalArgumentException("unclosed string");
                }
                cursor += 2;
                continue;
            }
            if (c == '"') {
                return cursor + 1;
            }
            cursor++;
        }
        throw new IllegalArgumentException("unclosed string");
    }

    private static int parseLiteral(String json, int index, int length) {
        int cursor = index;
        while (cursor < length
                && !isWhitespace(json.charAt(cursor))
                && ",]}:".indexOf(json.charAt(cursor)) < 0) {
            cursor++;
        }
        if (cursor == index) {
            throw new IllegalArgumentException("invalid json value");
        }
        return cursor;
    }

    private static int skipWhitespace(String json, int index, int length) {
        int cursor = index;
        while (cursor < length && isWhitespace(json.charAt(cursor))) {
            cursor++;
        }
        return cursor;
    }

    private static boolean isWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }
}
