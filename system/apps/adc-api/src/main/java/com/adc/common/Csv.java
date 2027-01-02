package com.adc.common;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 极简 CSV 生成器。
 * <p>
 * 中文用 UTF-8 BOM 开头（防 Windows Excel 乱码），转义按 RFC 4180，
 * 并对非数值字符串做 CSV 公式注入防护（防止用户录入的 `=CMD|...` 在 Excel 打开时执行）。
 */
public final class Csv {

    /** UTF-8 BOM：Excel 识别编码的依据，少这三个字节中文就乱码。 */
    private static final byte[] BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private Csv() {
    }

    public static byte[] bytes(List<List<Object>> rows) {
        StringBuilder sb = new StringBuilder();
        for (List<Object> row : rows) {
            for (int i = 0; i < row.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(cell(row.get(i)));
            }
            sb.append("\r\n");
        }
        byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[BOM.length + body.length];
        System.arraycopy(BOM, 0, out, 0, BOM.length);
        System.arraycopy(body, 0, out, BOM.length, body.length);
        return out;
    }

    private static String cell(Object v) {
        if (v == null) {
            return "";
        }
        String s = String.valueOf(v);
        // 数值类型（含负额金额如 -200.00）保持原样；文本字段若以公式触发符开头则前置单引号中和
        if (!(v instanceof Number) && isFormulaTrigger(s)) {
            s = "'" + s;
        }
        boolean needQuote = s.indexOf(',') >= 0 || s.indexOf('"') >= 0
                || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0;
        if (!needQuote) {
            return s;
        }
        return '"' + s.replace("\"", "\"\"") + '"';
    }

    private static boolean isFormulaTrigger(String s) {
        if (s.isEmpty()) {
            return false;
        }
        char first = s.charAt(0);
        return first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r';
    }
}
