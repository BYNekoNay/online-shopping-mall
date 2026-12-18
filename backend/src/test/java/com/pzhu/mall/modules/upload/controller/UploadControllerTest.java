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

    @Test
    void uploadImage_pathTraversalFilename_usesServerGeneratedName() throws Exception {
        // 文件名含 ../ 穿越：服务端必须用 UUID 重命名，且目标文件落在上传根目录内
        MockMultipartFile file = new MockMultipartFile("file", "../../evil.png", "image/png", new byte[]{1, 2, 3});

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
        MockMultipartFile file = new MockMultipartFile("file", "photo.jpeg", "image/jpeg", new byte[]{1, 2, 3, 4});

        var result = controller.uploadImage(file);

        String filename = result.getData().get("filename");
        assertTrue(filename.endsWith(".jpeg"));
        assertTrue(Files.exists(tempDir.resolve(filename)));
        assertEquals(4, Files.size(tempDir.resolve(filename)));
    }
}
