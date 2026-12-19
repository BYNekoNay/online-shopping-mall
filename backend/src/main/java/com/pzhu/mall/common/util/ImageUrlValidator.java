package com.pzhu.mall.common.util;

import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;

/**
 * 图片 URL 安全校验公共工具（第7批 P2-12）。
 *
 * <p>仅允许空串/null（表示清空）或 http(s):// 与站内绝对路径 {@code /xxx}；
 * 明确禁止协议相对 URL {@code //evil.com/x.png}（浏览器会按当前协议外链加载）。</p>
 */
public final class ImageUrlValidator {

    private ImageUrlValidator() {
    }

    public static void requireSafeImageUrl(String url, String fieldLabel) {
        if (url == null || url.trim().isEmpty()) {
            return;
        }
        String trimmed = url.trim();
        if (!trimmed.matches("^(https?://|/[^/]).*")) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    fieldLabel + "仅支持 http(s):// 或 / 开头的站内图片地址");
        }
    }
}