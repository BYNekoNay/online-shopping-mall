package com.pzhu.mall.modules.upload.controller;

import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 审计修复（P1-1）：图片上传接口安全校验单元测试。
 *
 * <p>覆盖：空文件 / 超限 / 扩展名白名单 / MIME 白名单 / 路径穿越文件名 / 合法上传落盘。</p>
 */
class UploadControllerTest {

    private UploadController controller;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        controller = new UploadController();
        ReflectionTestUtils.setField(controller, "uploadDir", tempDir.toString());
    }

    // ==================== 扩展名提取 ====================

    @Test
    void extractExtension_plainName() {
        assertEquals("jpg", UploadController.extractExtension("a.jpg"));
        assertEquals("png", UploadController.extractExtension("A.PNG"));
        assertEquals("webp", UploadController.extractExtension("  photo.webp  "));
    }

    @Test
    void extractExtension_stripsDirectoryPart() {
        // 客户端可能携带目录（含 ../ 穿越），必须先剥离再判定扩展名
        assertEquals("jpg", UploadController.extractExtension("../../evil.jpg"));
        assertEquals("jpg", UploadController.extractExtension("C:\\tmp\\evil.jpg"));
    }

    @Test
    void extractExtension_noExtensionOrTrailingDot_returnsEmpty() {
        assertEquals("", UploadController.extractExtension(null));
        assertEquals("", UploadController.extractExtension("noext"));
        assertEquals("", UploadController.extractExtension("trailing."));
    }

    // ==================== uploadImage 校验 ====================

    @Test
    void uploadImage_emptyFile_throws() {
        MockMultipartFile file = new MockMultipartFile("file", "a.jpg", "image/jpeg", new byte[0]);
        BusinessException ex = assertThrows(BusinessException.class, () -> controller.uploadImage(file));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    void uploadImage_nullFile_throws() {
        BusinessException ex = assertThrows(BusinessException.class, () -> controller.uploadImage(null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    void uploadImage_oversize_throws() {
        byte[] big = new byte[(int) (UploadController.MAX_IMAGE_SIZE + 1)];
        MockMultipartFile file = new MockMultipartFile("file", "a.jpg", "image/jpeg", big);
        BusinessException ex = assertThrows(BusinessException.class, () -> controller.uploadImage(file));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("5MB"));
    }

    @Test
    void uploadImage_illegalExtension_throws() {
        MockMultipartFile file = new MockMultipartFile("file", "evil.exe", "image/jpeg", new byte[]{1, 2, 3});
        BusinessException ex = assertThrows(BusinessException.class, () -> controller.uploadImage(file));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("jpg/jpeg/png/gif/webp"));
    }

    @Test
    void uploadImage_illegalMime_throws() {
        MockMultipartFile file = new MockMultipartFile("file", "a.jpg", "application/x-msdownload", new byte[]{1, 2, 3});
        BusinessException ex = assertThrows(BusinessException.class, () -> controller.uploadImage(file));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("文件类型不合法"));
    }

    private static byte[] validImageBytes(String format) throws Exception {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        assertTrue(javax.imageio.ImageIO.write(img, format, out));
        return out.toByteArray();
    }

    @Test
    void uploadImage_pathTraversalFilename_usesServerGeneratedName() throws Exception {
        // 文件名含 ../ 穿越：服务端必须用 UUID 重命名，且目标文件落在上传根目录内
        byte[] png = validImageBytes("png");
        MockMultipartFile file = new MockMultipartFile("file", "../../evil.png", "image/png", png);

        var result = controller.uploadImage(file);

        String filename = result.getData().get("filename");
        assertNotNull(filename);
        assertFalse(filename.contains(".."), "落盘文件名不得包含路径穿越片段");
        assertTrue(filename.matches("^[0-9a-f]{32}\\.png$"), "文件名应为 UUID + 白名单扩展名，实际: " + filename);
        assertEquals("/uploads/" + filename, result.getData().get("url"));
        // 文件确实落在上传根目录内
        assertTrue(Files.exists(tempDir.resolve(filename)));
        // 上传根目录之外不得产生文件
        assertFalse(Files.exists(tempDir.getParent().resolve("evil.png")));
    }

    @Test
    void uploadImage_validFile_returnsUrlAndWritesFile() throws Exception {
        byte[] jpeg = validImageBytes("jpg");
        MockMultipartFile file = new MockMultipartFile("file", "photo.jpeg", "image/jpeg", jpeg);

        var result = controller.uploadImage(file);

        String filename = result.getData().get("filename");
        assertTrue(filename.endsWith(".jpeg"));
        assertTrue(Files.exists(tempDir.resolve(filename)));
        assertEquals(jpeg.length, Files.size(tempDir.resolve(filename)));
    }

    @Test
    void uploadImage_fakeMagic_throws() {
        // 第6批 P1-9：扩展名/MIME 合法但文件头不是 JPEG → 拒绝
        MockMultipartFile file = new MockMultipartFile("file", "fake.jpg", "image/jpeg", new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12});
        BusinessException ex = assertThrows(BusinessException.class, () -> controller.uploadImage(file));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("文件头"));
    }

    @Test
    void uploadImage_pngMagicButUndecodable_throws() {
        // 第6批 P1-9：PNG 魔数正确但内容损坏，ImageIO.read 返回 null → 拒绝
        byte[] fake = new byte[32];
        fake[0] = (byte) 0x89; fake[1] = 'P'; fake[2] = 'N'; fake[3] = 'G';
        fake[4] = 0x0D; fake[5] = 0x0A; fake[6] = 0x1A; fake[7] = 0x0A;
        MockMultipartFile file = new MockMultipartFile("file", "broken.png", "image/png", fake);
        BusinessException ex = assertThrows(BusinessException.class, () -> controller.uploadImage(file));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("解码"));
    }
}
