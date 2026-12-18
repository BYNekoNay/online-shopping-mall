package com.pzhu.mall.modules.user.service;

import com.pzhu.mall.modules.user.entity.Address;
import com.pzhu.mall.modules.user.mapper.AddressMapper;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

@Service
public class AddressService {

    private final AddressMapper addressMapper;

    public AddressService(AddressMapper addressMapper) {
        this.addressMapper = addressMapper;
    }

    /**
     * 查询当前用户的所有地址。
     */
    public List<Address> listByUser(Long userId) {
        var qw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Address>();
        qw.eq(Address::getUserId, userId)
          .orderByDesc(Address::getIsDefault)
          .orderByDesc(Address::getCreateTime);
        return addressMapper.selectList(qw);
    }

    /**
     * 新增地址（DTO 入口，审计修复 P1-11：避免直接绑定实体造成 Mass Assignment）。
     */
    @Transactional(rollbackFor = Exception.class)
    public Long add(Long userId, com.pzhu.mall.modules.user.dto.AddressDTO dto) {
        return add(userId, dto == null ? new Address() : dto.toEntity());
    }

    /**
     * 新增地址。
     * <p>U-06 修复：用户无任何默认地址时，新地址自动设为默认（避免"无默认地址"状态）。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public Long add(Long userId, Address address) {
        // 安全修复：清空客户端可能传入的主键，防止 Mass Assignment 指定 ID 插入
        address.setId(null);
        address.setUserId(userId);
        // 审计修复（P1-11）：补回逻辑删除字段后显式置 0，避免 INSERT 写入 null
        address.setIsDeleted(0);
        boolean isDefaultRequested = address.getIsDefault() != null && address.getIsDefault() == 1;
        if (isDefaultRequested) {
            // 如果设为默认，先清除该用户的其他默认地址
            var uw = new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Address>();
            uw.set(Address::getIsDefault, 0).eq(Address::getUserId, userId);
            addressMapper.update(null, uw);
        } else {
            // U-06 修复：用户还没有任何地址/默认地址时，自动设为默认
            Long count = addressMapper.selectCount(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Address>()
                            .eq(Address::getUserId, userId)
                            .eq(Address::getIsDefault, 1)
            );
            if (count == null || count == 0) {
                address.setIsDefault(1);
            }
        }
        addressMapper.insert(address);
        return address.getId();
    }

    /**
     * 更新地址（DTO 入口，审计修复 P1-11：避免直接绑定实体造成 Mass Assignment）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void update(Long userId, Long addressId, com.pzhu.mall.modules.user.dto.AddressDTO dto) {
        update(userId, addressId, dto == null ? new Address() : dto.toEntity());
    }

    /**
     * 更新地址。
     *
     * <p>审计修复（P1-11）：保持"用户始终有默认地址"不变式 ——
     * 原地址是默认地址且本次请求改为非默认时，若还有其他未删地址则顺延最近一条为默认；
     * 若仅此一条则保持默认（否则用户会落入"无默认地址"状态，下单选地址异常）。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void update(Long userId, Long addressId, Address data) {
        Address exist = addressMapper.selectById(addressId);
        if (exist == null || !Objects.equals(exist.getUserId(), userId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        boolean wasDefault = Integer.valueOf(1).equals(exist.getIsDefault());
        Integer requestedDefault = data.getIsDefault();

        if (Integer.valueOf(1).equals(requestedDefault)) {
            var uw = new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Address>();
            uw.set(Address::getIsDefault, 0).eq(Address::getUserId, userId);
            addressMapper.update(null, uw);
        } else if (wasDefault && Integer.valueOf(0).equals(requestedDefault)) {
            // 取消默认：把默认身份顺延给最近创建的其他地址；仅此一条则保持默认
            List<Address> others = addressMapper.selectList(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Address>()
                            .eq(Address::getUserId, userId)
                            .ne(Address::getId, addressId)
                            .orderByDesc(Address::getCreateTime)
            );
            if (others != null && !others.isEmpty()) {
                Address next = others.get(0);
                next.setIsDefault(1);
                addressMapper.updateById(next);
            } else {
                data.setIsDefault(1);
            }
        }
        data.setId(addressId);
        data.setUserId(userId);
        addressMapper.updateById(data);
    }

    /**
     * 删除地址。
     * <p>U-05 修复：删除默认地址后，自动将最近创建的地址补为默认，避免"无默认地址"状态。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(Long userId, Long addressId) {
        Address exist = addressMapper.selectById(addressId);
        if (exist == null || !Objects.equals(exist.getUserId(), userId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        boolean wasDefault = exist.getIsDefault() != null && exist.getIsDefault() == 1;
        addressMapper.deleteById(addressId);
        // U-05 修复：删除默认地址后补位
        if (wasDefault) {
            List<Address> rest = addressMapper.selectList(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Address>()
                            .eq(Address::getUserId, userId)
                            .orderByDesc(Address::getCreateTime)
            );
            if (!rest.isEmpty()) {
                Address first = rest.get(0);
                first.setIsDefault(1);
                addressMapper.updateById(first);
            }
        }
    }
}
