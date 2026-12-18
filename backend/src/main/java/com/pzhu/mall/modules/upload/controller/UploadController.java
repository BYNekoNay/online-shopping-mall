package com.pzhu.mall.modules.upload.controller;

import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.result.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 图片上传接口（审计修复 P1-1）。
 *
 * <p>此前前端商品图集/店铺装修图只能填外链 URL，演示依赖外网图片（picsum 等），
 * 断网即裂图。现提供 {@code POST /api/upload/image} 落盘到本地 {@code mall.upload.dir}，
 * 并由 {@code WebMvcConfig} 映射 {@code /uploads/**} 静态访问。</p>
 *
 * <p>安全约束：
 * <ul>
 *   <li>接口位于 {@code /api/**} 下，未在 JwtInterceptor 白名单中，必须登录；</li>
 *   <li>文件非空 + 大小上限 5MB（spring.servlet.multipart.max-file-size 兜底 10MB）；</li>
 *   <li>扩展名与 MIME 双白名单（jpg/jpeg/png/gif/webp）；</li>
 *   <li>落盘文件名由服务端 UUID 生成，扩展名白名单校验后再拼接，并用
 *       {@code normalize().startsWith(baseDir)} 二次校验，杜绝 {@code ../} 路径穿越。</li>
 * </ul>
 */
@Tag(name = "文件上传")
@RestController
@RequestMapping("/api/upload")
public class UploadController {

    private static final Logger log = LoggerFactory.getLogger(UploadController.class);

    /** 单张图片大小上限：5MB */
    public static final long MAX_IMAGE_SIZE = 5L * 1024 * 1024;

    /** 允许的扩展名白名单（小写、不含点） */
    public static final Set<String> ALLOWED_EXTENSIONS = Set.of("jpg", "jpeg", "png", "gif", "webp");

    /** 允许的 MIME 白名单（小写） */
    public static final Set<String> ALLOWED_MIME_TYPES =
            Set.of("image/jpeg", "image/jpg", "image/png", "image/gif", "image/webp");

    /** 上传根目录（环境变量 MALL_UPLOAD_DIR 注入，容器内通常为 /data/mall/uploads） */
    @Value("${mall.upload.dir:./uploads}")
    private String uploadDir;

    @Operation(summary = "上传图片（需登录），返回可直接访问的 /uploads/{filename}")
    @PostMapping("/image")
    public Result<Map<String, String>> uploadImage(@RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "上传文件不能为空");
        }
        if (file.getSize() > MAX_IMAGE_SIZE) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "图片大小不能超过 5MB");
        }
        String ext = extractExtension(file.getOriginalFilename());
        if (!ALLOWED_EXTENSIONS.contains(ext)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "仅支持 jpg/jpeg/png/gif/webp 格式图片");
        }
        String mime = file.getContentType();
        if (mime == null || !ALLOWED_MIME_TYPES.contains(mime.toLowerCase(Locale.ROOT))) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "文件类型不合法，仅支持图片");
        }

        // 文件名完全由服务端 UUID 生成（扩展名已白名单校验），用户输入不参与路径拼接
        String filename = UUID.randomUUID().toString().replace("-", "") + "." + ext;
        Path baseDir = Paths.get(uploadDir).toAbsolutePath().normalize();
        Path target = baseDir.resolve(filename).normalize();
        // 路径穿越兜底校验：目标必须落在上传根目录内
        if (!target.startsWith(baseDir)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "文件路径不合法");
        }

        try {
            Files.createDirectories(baseDir);
            file.transferTo(target.toFile());
        } catch (IOException e) {
            log.error("[上传] 写入文件失败 dir={} filename={}", baseDir, filename, e);
            throw new BusinessException(ErrorCode.SYSTEM_BUSY, "图片上传失败，请稍后重试");
        }

        Map<String, String> data = new HashMap<>(4);
        data.put("url", "/uploads/" + filename);
        data.put("filename", filename);
        return Result.success(data);
    }

    /**
     * 提取小写扩展名（不含点）。无扩展名或以点结尾时返回空串（必然不在白名单中）。
     * <p>先剥离客户端可能携带的目录部分，避免 {@code ../../evil.jpg} 影响扩展名判定。</p>
     */
    static String extractExtension(String originalFilename) {
        if (originalFilename == null) {
            return "";
        }
        String name = originalFilename.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
