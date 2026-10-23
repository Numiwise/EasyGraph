// 包声明：通用小工具放在 util 包，业务层可直接静态调用
package com.lightrag.easygraph.util;

/**
 * 徽标（icon）清洗工具。
 *
 * 徽标是主题卡 / 子主题卡右上角那个汉字，来自 LLM 建议或用户输入。
 * LLM 偶尔会返回整段说明或空值，必须在落库前统一清洗，保证前端永远有字可显示。
 */
public final class IconUtils {

    // 工具类不允许实例化
    private IconUtils() {
    }

    /**
     * 清洗徽标。
     *
     * 规则：
     *   1) null / 空串 / 纯空白 → 返回名字首字符；
     *   2) 长度 > 2 个字符（用户把整段说明粘进 icon 字段等脏值）→ 同样落回名字首字；
     *   3) emoji 可能占 2 个 char，按 codePoint 截取，避免截半个字符出现乱码。
     *
     * @param icon LLM 建议的徽标或用户自选的字（可空）
     * @param name 子主题名（icon 不可用时的兜底来源）
     * @return 清洗后的单字符徽标
     */
    public static String normalizeIcon(String icon, String name) {
        // 徽标本身可用（非空且不超过 2 个字符）就原样返回
        if (icon != null) {
            // 先 trim：去掉用户误粘的空白字符
            String t = icon.trim();
            // codePointCount 按"字符"计数：emoji 占 2 个 char 但只算 1-2 个字符
            if (!t.isEmpty() && t.codePointCount(0, t.length()) <= 2) {
                return t;
            }
        }
        // 名字也没有就给问号兜底，保证卡片右上角永远有字
        if (name == null || name.isBlank()) return "?";
        // 去掉名字首尾空白，避免取到空格当徽标
        String n = name.trim();
        // 按 codePoint 取首个"字符"，emoji 名字也不截半
        return n.substring(0, n.offsetByCodePoints(0, 1));
    }
}
