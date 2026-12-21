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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Locale;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.annotation.Resource;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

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

    /** 单用户图片上传频控（默认每 60 秒最多 20 次） */
    public static final int MAX_UPLOADS_PER_MINUTE = 20;

    /** 图片最大像素数（防解码炸弹 OOM） */
    public static final long MAX_IMAGE_PIXELS = 25_000_000L;
    public static final int MAX_IMAGE_DIMENSION = 10_000;

    private static final org.springframework.data.redis.core.script.DefaultRedisScript<Long> RATE_LIMIT_SCRIPT =
            new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                    "local c = redis.call('INCR', KEYS[1])\n"
                            + "if c == 1 then redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1])) end\n"
                            + "return c",
                    Long.class);

    @Resource
    private org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;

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

        // 第6批 P1-9：单用户 Redis 频控（登录用户维度，60 秒窗口）
        checkUploadRateLimit();

        byte[] content;
        try {
            content = file.getBytes();
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "读取上传文件失败");
        }
        // 第6批 P1-9：魔数 + 真实图像解码双重校验，防止改扩展名/MIME 上传任意文件
        validateImageContent(content, ext);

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
            Files.write(target, content);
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
     * 第6批 P1-9：单用户上传频控（INCR + 首次设置 60s 过期）。
     */
    private void checkUploadRateLimit() {
        if (stringRedisTemplate == null) {
            return;
        }
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        if (userId == null) {
            return;
        }
        String key = com.pzhu.mall.common.config.RedisKeyPrefix.UPLOAD + ":rate:" + userId;
        try {
            Long count = stringRedisTemplate.execute(RATE_LIMIT_SCRIPT,
                    java.util.Collections.singletonList(key), "60");
            if (count != null && count > MAX_UPLOADS_PER_MINUTE) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "图片上传过于频繁，请 1 分钟后再试");
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            // Redis 不可用时不阻断上传主链路（降级放行）
            log.warn("[上传] 频控校验异常，降级放行 userId={}", userId, e);
        }
    }

    /**
     * 第6批 P1-9：校验文件头魔数与扩展名一致，并用 ImageIO.read 确认是合法图像。
     */
    static void validateImageContent(byte[] content, String ext) {
        if (content == null || content.length < 12) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "图片内容不合法");
        }
        boolean magicOk;
        boolean decodable = true;
        switch (ext) {
            case "jpg":
            case "jpeg":
                magicOk = (content[0] & 0xFF) == 0xFF && (content[1] & 0xFF) == 0xD8
                        && (content[2] & 0xFF) == 0xFF;
                break;
            case "png":
                magicOk = (content[0] & 0xFF) == 0x89 && content[1] == 'P' && content[2] == 'N' && content[3] == 'G'
                        && content[4] == 0x0D && content[5] == 0x0A && content[6] == 0x1A && content[7] == 0x0A;
                break;
            case "gif":
                magicOk = content[0] == 'G' && content[1] == 'I' && content[2] == 'F' && content[3] == '8'
                        && (content[4] == '7' || content[4] == '9') && content[5] == 'a';
                break;
            case "webp":
                magicOk = content[0] == 'R' && content[1] == 'I' && content[2] == 'F' && content[3] == 'F'
                        && content[8] == 'W' && content[9] == 'E' && content[10] == 'B' && content[11] == 'P';
                // 标准 JDK ImageIO 默认不含 WebP 解码器，魔数与 RIFF 结构校验通过即放行
                decodable = false;
                break;
            default:
                magicOk = false;
        }
        if (!magicOk) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "图片文件头校验失败，文件内容与扩展名不匹配");
        }
        if (decodable) {
            try (ByteArrayInputStream in = new ByteArrayInputStream(content);
                 ImageInputStream iis = ImageIO.createImageInputStream(in)) {
                if (iis == null) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "图片解码失败，请上传合法图片");
                }
                Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
                if (!readers.hasNext()) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "图片解码失败，请上传合法图片");
                }
                ImageReader reader = readers.next();
                try {
                    reader.setInput(iis, true, true);
                    long width = reader.getWidth(0);
                    long height = reader.getHeight(0);
                    if (width <= 0 || height <= 0 || width > MAX_IMAGE_DIMENSION || height > MAX_IMAGE_DIMENSION
                            || width * height > MAX_IMAGE_PIXELS) {
                        throw new BusinessException(ErrorCode.PARAM_ERROR, "图片分辨率过大，宽高不得超过10000且总像素不超过2500万");
                    }
                    if (reader.read(0) == null) {
                        throw new BusinessException(ErrorCode.PARAM_ERROR, "图片解码失败，请上传合法图片");
                    }
                } finally {
                    reader.dispose();
                }
            } catch (BusinessException e) {
                throw e;
            } catch (java.io.IOException | RuntimeException e) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "图片解码失败，请上传合法图片");
            }
        }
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
