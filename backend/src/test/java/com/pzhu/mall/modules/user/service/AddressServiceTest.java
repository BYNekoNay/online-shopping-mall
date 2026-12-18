package com.pzhu.mall.modules.user.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.user.entity.Address;
import com.pzhu.mall.modules.user.mapper.AddressMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * AddressService 单元测试（CRUD + 默认地址规则 U-05/U-06 + IDOR 防护）。
 * <p>覆盖 docs/32 批次1 的 U-T01~06 用例。</p>
 */
class AddressServiceTest {

    private AddressMapper addressMapper;
    private AddressService service;

    @BeforeAll
    static void initTableInfo() {
        // MyBatis-Plus lambda 缓存初始化（Address::getXxx 解析需要 TableInfo）
        if (!TableInfoHelper.getTableInfos().stream()
                .anyMatch(t -> t.getEntityType() == Address.class)) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Address.class);
        }
    }

    @BeforeEach
    void setUp() {
        addressMapper = mock(AddressMapper.class);
        service = new AddressService(addressMapper);
    }

    // ==================== listByUser ====================

    @Test
    void listByUser_returnsUserAddresses() {
        when(addressMapper.selectList(any())).thenReturn(Collections.emptyList());

        assertTrue(service.listByUser(100L).isEmpty());
        verify(addressMapper).selectList(any());
    }

    // ==================== add ====================

    @Test
    void add_firstAddress_autoSetsDefault() {
        // U-06 修复验证：用户无默认地址 → 新地址自动设为默认
        Address a = new Address();
        a.setId(1L);
        a.setIsDefault(0);
        when(addressMapper.selectCount(any())).thenReturn(0L);
        when(addressMapper.insert(any())).thenAnswer(inv -> {
            inv.getArgument(0, Address.class).setId(1L);
            return 1;
        });

        Long id = service.add(100L, a);

        assertEquals(1L, id);
        assertEquals(Integer.valueOf(1), a.getIsDefault());
        assertEquals(100L, a.getUserId());
        verify(addressMapper, never()).update(any(), any());
    }

    @Test
    void add_notRequestDefault_hasExistingDefault_keepsNonDefault() {
        Address a = new Address();
        a.setId(2L);
        a.setIsDefault(0);
        when(addressMapper.selectCount(any())).thenReturn(1L);
        when(addressMapper.insert(any())).thenReturn(1);

        service.add(100L, a);

        assertEquals(Integer.valueOf(0), a.getIsDefault());
        verify(addressMapper, never()).update(any(), any());
    }

    @Test
    void add_requestDefault_clearsOthers() {
        // 显式设默认 → 先清空该用户其他默认地址
        Address a = new Address();
        a.setId(3L);
        a.setIsDefault(1);
        when(addressMapper.insert(any())).thenReturn(1);

        service.add(100L, a);

        verify(addressMapper).update(isNull(), any());
        assertEquals(Integer.valueOf(1), a.getIsDefault());
    }

    // ==================== update ====================

    @Test
    void update_notOwner_throwsNotFound() {
        // IDOR 防护：他人地址不可改
        Address exist = new Address();
        exist.setId(1L);
        exist.setUserId(999L);
        when(addressMapper.selectById(1L)).thenReturn(exist);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.update(100L, 1L, new Address()));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getCode());
    }

    @Test
    void update_notExist_throws() {
        when(addressMapper.selectById(1L)).thenReturn(null);

        assertThrows(BusinessException.class, () -> service.update(100L, 1L, new Address()));
    }

    @Test
    void update_success_ownerCanUpdate() {
        Address exist = new Address();
        exist.setId(1L);
        exist.setUserId(100L);
        when(addressMapper.selectById(1L)).thenReturn(exist);
        Address data = new Address();
        data.setDetail("新地址");

        service.update(100L, 1L, data);

        assertEquals(1L, data.getId());
        assertEquals(100L, data.getUserId());
        verify(addressMapper).updateById(data);
    }

    @Test
    void update_setDefault_clearsOthers() {
        Address exist = new Address();
        exist.setId(1L);
        exist.setUserId(100L);
        when(addressMapper.selectById(1L)).thenReturn(exist);
        Address data = new Address();
        data.setIsDefault(1);

        service.update(100L, 1L, data);

        verify(addressMapper).update(isNull(), any());
        verify(addressMapper).updateById(data);
    }

    // ==================== 第 3 批 P1-11：默认地址不变式 ====================

    @Test
    void update_defaultToNonDefault_promotesAnother() {
        // P1-11：原地址是默认且请求改为非默认 → 顺延最近创建的其他地址为默认
        Address exist = new Address();
        exist.setId(1L);
        exist.setUserId(100L);
        exist.setIsDefault(1);
        when(addressMapper.selectById(1L)).thenReturn(exist);

        Address other = new Address();
        other.setId(2L);
        other.setUserId(100L);
        other.setIsDefault(0);
        when(addressMapper.selectList(any())).thenReturn(Collections.singletonList(other));

        Address data = new Address();
        data.setIsDefault(0);
        data.setDetail("新地址");

        service.update(100L, 1L, data);

        assertEquals(Integer.valueOf(1), other.getIsDefault(), "其他地址应顺延为默认");
        verify(addressMapper).updateById(other);
        verify(addressMapper).updateById(data);
    }

    @Test
    void update_defaultToNonDefault_onlyOne_keepsDefault() {
        // P1-11：仅此一条地址时取消默认 → 保持默认（避免用户落入"无默认地址"状态）
        Address exist = new Address();
        exist.setId(1L);
        exist.setUserId(100L);
        exist.setIsDefault(1);
        when(addressMapper.selectById(1L)).thenReturn(exist);
        when(addressMapper.selectList(any())).thenReturn(Collections.emptyList());

        Address data = new Address();
        data.setIsDefault(0);

        service.update(100L, 1L, data);

        assertEquals(Integer.valueOf(1), data.getIsDefault(), "仅此一条地址时必须保持默认");
        verify(addressMapper, never()).update(isNull(), any());
    }

    @Test
    void add_setsIsDeletedZero() {
        // P1-11：补回逻辑删除字段后，新增地址显式置 is_deleted=0
        Address a = new Address();
        a.setIsDefault(0);
        when(addressMapper.selectCount(any())).thenReturn(0L);
        when(addressMapper.insert(any())).thenReturn(1);

        service.add(100L, a);

        assertEquals(Integer.valueOf(0), a.getIsDeleted());
    }

    @Test
    void add_dtoOnlyCopiesWhitelistedFields() {
        // P1-11：DTO 入口只开放业务字段，id/userId/isDeleted 一律由服务端赋值
        var dto = new com.pzhu.mall.modules.user.dto.AddressDTO();
        dto.setReceiver("张三");
        dto.setPhone("13800000000");
        dto.setProvince("四川省");
        dto.setCity("成都市");
        dto.setDistrict("双流区");
        dto.setDetail("某某路 1 号");
        dto.setIsDefault(0);
        when(addressMapper.selectCount(any())).thenReturn(0L);
        when(addressMapper.insert(any())).thenReturn(1);

        service.add(100L, dto);

        org.mockito.ArgumentCaptor<Address> captor = org.mockito.ArgumentCaptor.forClass(Address.class);
        verify(addressMapper).insert(captor.capture());
        Address saved = captor.getValue();
        assertEquals("张三", saved.getReceiver());
        assertEquals("双流区", saved.getDistrict());
        assertEquals(100L, saved.getUserId());
        assertNull(saved.getId());
        assertEquals(Integer.valueOf(0), saved.getIsDeleted());
    }

    // ==================== delete ====================

    @Test
    void delete_notOwner_throws() {
        Address exist = new Address();
        exist.setId(1L);
        exist.setUserId(999L);
        when(addressMapper.selectById(1L)).thenReturn(exist);

        assertThrows(BusinessException.class, () -> service.delete(100L, 1L));
    }

    @Test
    void delete_defaultAddress_promotesNewest() {
        // U-05 修复验证：删除默认地址后，最近创建的补为默认
        Address exist = new Address();
        exist.setId(1L);
        exist.setUserId(100L);
        exist.setIsDefault(1);
        when(addressMapper.selectById(1L)).thenReturn(exist);

        Address next = new Address();
        next.setId(2L);
        next.setUserId(100L);
        next.setIsDefault(0);
        when(addressMapper.selectList(any())).thenReturn(Arrays.asList(next));

        service.delete(100L, 1L);

        verify(addressMapper).deleteById(1L);
        assertEquals(Integer.valueOf(1), next.getIsDefault());
        verify(addressMapper).updateById(next);
    }

    @Test
    void delete_defaultAddress_noRemaining_skipPromotion() {
        Address exist = new Address();
        exist.setId(1L);
        exist.setUserId(100L);
        exist.setIsDefault(1);
        when(addressMapper.selectById(1L)).thenReturn(exist);
        when(addressMapper.selectList(any())).thenReturn(Collections.emptyList());

        service.delete(100L, 1L);

        verify(addressMapper).deleteById(1L);
        verify(addressMapper, never()).updateById(any());
    }

    @Test
    void delete_nonDefault_simpleDelete() {
        Address exist = new Address();
        exist.setId(1L);
        exist.setUserId(100L);
        exist.setIsDefault(0);
        when(addressMapper.selectById(1L)).thenReturn(exist);

        service.delete(100L, 1L);

        verify(addressMapper).deleteById(1L);
        verify(addressMapper, never()).selectList(any());
    }
}
