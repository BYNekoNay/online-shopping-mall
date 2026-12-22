package com.pzhu.mall.modules.logistics.service;

import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.modules.logistics.entity.FreightTemplate;
import com.pzhu.mall.modules.logistics.mapper.FreightTemplateMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 运费服务。
 */
@Service
public class FreightService {

    private static final Logger log = LoggerFactory.getLogger(FreightService.class);
    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    @Resource
    private FreightTemplateMapper freightTemplateMapper;

    /** #25 L-2：支持显式列级更新（含将 free_shipping_threshold 写回 NULL）。 */
    public void updateTemplate(
            com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<FreightTemplate> wrapper) {
        freightTemplateMapper.update(null, wrapper);
    }

    
    /**
     * 省份-大区映射表（简化版）。
     */
    private static final Map<String, String> PROVINCE_REGION = Map.ofEntries(
        Map.entry("北京", "华北"), Map.entry("天津", "华北"), Map.entry("河北", "华北"), Map.entry("山西", "华北"), Map.entry("内蒙古", "华北"),
        Map.entry("上海", "华东"), Map.entry("江苏", "华东"), Map.entry("浙江", "华东"), Map.entry("安徽", "华东"), Map.entry("福建", "华东"), Map.entry("江西", "华东"), Map.entry("山东", "华东"),
        Map.entry("广东", "华南"), Map.entry("广西", "华南"), Map.entry("海南", "华南"),
        Map.entry("河南", "华中"), Map.entry("湖北", "华中"), Map.entry("湖南", "华中"),
        Map.entry("重庆", "西南"), Map.entry("四川", "西南"), Map.entry("贵州", "西南"), Map.entry("云南", "西南"), Map.entry("西藏", "西南"),
        Map.entry("陕西", "西北"), Map.entry("甘肃", "西北"), Map.entry("青海", "西北"), Map.entry("宁夏", "西北"), Map.entry("新疆", "西北"),
        Map.entry("辽宁", "东北"), Map.entry("吉林", "东北"), Map.entry("黑龙江", "东北"),
        // LG-03 修复：补港澳台地区（此前缺失，按大区配置时覆盖不全）
        Map.entry("香港", "华南"), Map.entry("澳门", "华南"), Map.entry("台湾", "华东")
    );

    /**
     * 审计修复（P0-6）：行政后缀（长的在前，避免"广西壮族自治区"被误剥成"广西壮族"）。
     * 映射表 PROVINCE_REGION 使用短省名（"广东"/"广西"/"新疆"），收货地址里的全称
     * （"广东省"/"广西壮族自治区"/"新疆维吾尔自治区"/"香港特别行政区"）原实现永远命中不了 → 区域运费 100% 失效。
     */
    private static final String[] PROVINCE_SUFFIXES = {
        "壮族自治区", "回族自治区", "维吾尔自治区", "自治区", "特别行政区", "省", "市"
    };

    /**
     * 归一化省份名称并查大区：剥离行政后缀后查 PROVINCE_REGION。
     *
     * @return 命中返回大区；未命中返回 "default"
     */
    private String resolveRegion(String province) {
        if (province == null || province.isBlank()) {
            return "default";
        }
        String normalized = province.trim();
        for (String suffix : PROVINCE_SUFFIXES) {
            if (normalized.length() > suffix.length() && normalized.endsWith(suffix)) {
                normalized = normalized.substring(0, normalized.length() - suffix.length());
                break;
            }
        }
        return PROVINCE_REGION.getOrDefault(normalized, "default");
    }

    /**
     * 计算运费。
     * <p>LG-01 修复：多模板时按 id 升序取最先创建的模板（原 LIMIT 1 无排序结果不确定）。</p>
     */
    public BigDecimal calculate(Long shopId, String province, BigDecimal goodsAmount) {
        BigDecimal fee = doCalculate(shopId, province, goodsAmount);
        return (fee == null ? BigDecimal.ZERO : fee).setScale(2, java.math.RoundingMode.HALF_UP);
    }

    private BigDecimal doCalculate(Long shopId, String province, BigDecimal goodsAmount) {
        List<FreightTemplate> templates = freightTemplateMapper.selectList(
            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<FreightTemplate>()
                .eq(FreightTemplate::getShopId, shopId)
                .eq(FreightTemplate::getIsDeleted, 0)
                .orderByAsc(FreightTemplate::getId)
                .last("LIMIT 1")
        );

        if (templates.isEmpty()) {
            return BigDecimal.ZERO; // 未配置模板默认免运费
        }

        FreightTemplate template = templates.get(0);

        // 满额免邮
        if (template.getFreeShippingThreshold() != null
                && goodsAmount != null
                && goodsAmount.compareTo(template.getFreeShippingThreshold()) >= 0) {
            return BigDecimal.ZERO;
        }

        // 审计修复（P0-6）：province 为 null/空白时直接走默认运费
        // （原实现 PROVINCE_REGION.getOrDefault(province, ...) 在 province=null 时抛 NPE）
        if (province == null || province.isBlank()) {
            return template.getDefaultFee() != null ? template.getDefaultFee() : BigDecimal.ZERO;
        }

        String region = resolveRegion(province);

        // 解析 region_rule_json
        if (template.getRegionRuleJson() != null && !template.getRegionRuleJson().isEmpty()) {
            try {
                List<Map<String, Object>> rules = MAPPER.readValue(template.getRegionRuleJson(), List.class);
                for (Map<String, Object> rule : rules) {
                    Object regionObj = rule.get("region");
                    if (regionObj != null && Objects.equals(region, regionObj.toString())) {
                        Object feeObj = rule.getOrDefault("fee", 0);
                        BigDecimal fee = new BigDecimal(feeObj.toString());
                        // 兜底：即使库中存在历史脏数据（负运费）也不允许产生负向运费
                        return fee.compareTo(BigDecimal.ZERO) < 0 ? BigDecimal.ZERO : fee;
                    }
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException | NumberFormatException | ClassCastException e) {
                log.warn("[运费] 解析 region_rule_json 失败 shopId={} rule={}", shopId, template.getRegionRuleJson(), e);
            }
        }
        return template.getDefaultFee() != null ? template.getDefaultFee() : BigDecimal.ZERO;
    }

    /**
     * 获取店铺运费模板列表。
     */
    public List<FreightTemplate> listByShop(Long shopId) {
        return freightTemplateMapper.selectList(
            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<FreightTemplate>()
                .eq(FreightTemplate::getShopId, shopId)
                .eq(FreightTemplate::getIsDeleted, 0)
        );
    }

    /**
     * 按 ID 获取运费模板（用于归属校验）。
     */
    public FreightTemplate getById(Long id) {
        return freightTemplateMapper.selectById(id);
    }

    /**
     * 保存运费模板。
     * <p>LG-02 修复：金额非负校验 + region_rule_json 合法性校验；
     * #25 L-9：默认运费/包邮门槛/区域运费统一最多两位小数，区域条目校验 region 与 fee。</p>
     */
    public void save(FreightTemplate template) {
        validateTemplateFields(template);
        if (template.getId() == null) {
            freightTemplateMapper.insert(template);
        } else {
            freightTemplateMapper.updateById(template);
        }
    }

    /**
     * 校验运费模板字段（创建与更新共用），并将空白 regionRuleJson 归一化为 "[]"。
     */
    public static void validateTemplateFields(FreightTemplate template) {
        if (template == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "运费模板不能为空");
        }
        requireNonNegativeTwoDecimals(template.getDefaultFee(), "默认运费");
        requireNonNegativeTwoDecimals(template.getFreeShippingThreshold(), "包邮门槛");
        if (template.getRegionRuleJson() == null || template.getRegionRuleJson().isBlank()) {
            template.setRegionRuleJson("[]");
            return;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode root = MAPPER.readTree(template.getRegionRuleJson());
            if (!root.isArray()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "运费区域规则必须是数组");
            }
            java.util.Set<String> regions = new java.util.HashSet<>();
            for (com.fasterxml.jackson.databind.JsonNode rule : root) {
                if (rule == null || !rule.isObject()) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "运费区域规则每条必须为对象");
                }
                com.fasterxml.jackson.databind.JsonNode region = rule.get("region");
                if (region == null || !region.isTextual() || region.asText().trim().isEmpty()) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "运费区域规则每条必须包含非空 region");
                }
                if (!regions.add(region.asText().trim())) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "运费区域规则 region 不能重复");
                }
                com.fasterxml.jackson.databind.JsonNode fee = rule.get("fee");
                if (fee == null || !fee.isNumber()) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "运费区域规则每条必须包含数字类型的 fee");
                }
                BigDecimal feeValue = fee.decimalValue();
                if (feeValue.compareTo(BigDecimal.ZERO) < 0) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "区域运费不能为负数");
                }
                if (feeValue.stripTrailingZeros().scale() > 2) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "区域运费最多保留两位小数");
                }
            }
        } catch (BusinessException e) {
            throw e;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "运费区域规则 JSON 格式不正确");
        }
    }

    private static void requireNonNegativeTwoDecimals(BigDecimal value, String label) {
        if (value == null) {
            return;
        }
        if (value.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, label + "不能为负数");
        }
        if (value.stripTrailingZeros().scale() > 2) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, label + "最多保留两位小数");
        }
    }
}
