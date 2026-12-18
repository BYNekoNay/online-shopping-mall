package com.pzhu.mall.modules.admin.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.modules.admin.entity.OperationLog;
import com.pzhu.mall.modules.admin.mapper.OperationLogMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * OperationLogService 单元测试（E-1 覆盖率补测：admin.service 29% → ≥80%）。
 */
class OperationLogServiceTest {

    private OperationLogMapper operationLogMapper;
    private OperationLogService service;

    @BeforeAll
    static void initTableInfo() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, OperationLog.class);
    }

    @BeforeEach
    void setUp() {
        operationLogMapper = mock(OperationLogMapper.class);
        service = new OperationLogService();
        inject(service, "operationLogMapper", operationLogMapper);
    }

    @Test
    void record_defaultRole_isAdmin() {
        // OL-01：默认角色=3（管理员），字段完整
        service.record(100L, "禁用用户", "用户#5");
        org.mockito.ArgumentCaptor<OperationLog> captor =
                org.mockito.ArgumentCaptor.forClass(OperationLog.class);
        verify(operationLogMapper).insert(captor.capture());
        OperationLog log = captor.getValue();
        assertEquals(100L, log.getOperatorId());
        assertEquals(3, log.getOperatorRole());
        assertEquals("禁用用户", log.getOperation());
        assertEquals("用户#5", log.getTarget());
        assertNotNull(log.getCreateTime());
    }

    @Test
    void record_merchantRole_usesProvidedRole() {
        // OL-02：商家角色（2）参数化
        service.record(200L, 2, "发货", "订单#1");
        verify(operationLogMapper).insert(argThat(l ->
                l.getOperatorRole() == 2 && l.getOperatorId() == 200L && "发货".equals(l.getOperation())));
    }

    @Test
    void record_nullRole_defaultsToAdmin() {
        // OL-03：operatorRole=null → 回退 3
        service.record(100L, null, "操作", "目标");
        verify(operationLogMapper).insert(argThat(l -> l.getOperatorRole() == 3));
    }

    @Test
    void record_overlongFields_truncatedTo100() {
        // 第 3 批 P1-9：operation/target 均为 VARCHAR(100)，超长会导致审核事务整体回滚
        String longOperation = "操".repeat(150);
        String longTarget = "标".repeat(150);

        service.record(100L, 3, longOperation, longTarget);

        org.mockito.ArgumentCaptor<OperationLog> captor =
                org.mockito.ArgumentCaptor.forClass(OperationLog.class);
        verify(operationLogMapper).insert(captor.capture());
        OperationLog log = captor.getValue();
        assertEquals(100, log.getOperation().length());
        assertEquals(100, log.getTarget().length());
        assertTrue(longOperation.startsWith(log.getOperation()), "截断应保留前缀内容");
    }

    @Test
    void record_exactLength_notTruncated() {
        // P1-9：恰好 100 字符不截断
        String exact = "a".repeat(100);
        service.record(100L, 3, exact, exact);
        verify(operationLogMapper).insert(argThat(l ->
                exact.equals(l.getOperation()) && exact.equals(l.getTarget())));
    }

    @Test
    void record_nullFields_stayNull() {
        // P1-9：null 不做截断处理
        service.record(100L, 3, null, null);
        verify(operationLogMapper).insert(argThat(l ->
                l.getOperation() == null && l.getTarget() == null));
    }

    private static void inject(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
