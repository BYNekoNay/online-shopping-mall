package com.pzhu.mall.common.util;

/**
 * SQL LIKE 关键词转义工具（审计修复 P2）。
 *
 * <p>用户输入的搜索关键词直接拼进 {@code LIKE '%kw%'} 时，{@code %}、{@code _}、{@code \}
 * 会被当作通配符/转义符：轻则结果失真（搜 "100%" 命中全部商品），重则可构造极宽匹配放大查询开销。
 * 统一转义为 {@code \%} / {@code \_} / {@code \\}（MySQL 默认以反斜杠为 LIKE 转义符）。</p>
 */
public final class SqlLikeUtils {

    private SqlLikeUtils() {
    }

    /**
     * 转义 LIKE 关键词中的 {@code \}、{@code %}、{@code _}。
     * null 原样返回；空白字符串原样返回（调用方自行决定是否跳过空关键词）。
     */
    public static String escape(String keyword) {
        if (keyword == null || keyword.isEmpty()) {
            return keyword;
        }
        StringBuilder sb = new StringBuilder(keyword.length() + 8);
        for (int i = 0; i < keyword.length(); i++) {
            char c = keyword.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /** 分页参数下界保护：pageNum &lt; 1 归 1。 */
    public static int safePageNum(Integer pageNum) {
        return (pageNum == null || pageNum < 1) ? 1 : pageNum;
    }

    /** 分页参数保护：pageSize 钳制到 [1, 100]，null/非法回退 defaultSize。 */
    public static int safePageSize(Integer pageSize, int defaultSize) {
        if (pageSize == null || pageSize < 1) {
            return defaultSize;
        }
        return Math.min(pageSize, 100);
    }
}