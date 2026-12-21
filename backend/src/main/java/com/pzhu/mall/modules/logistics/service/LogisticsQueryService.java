package com.pzhu.mall.modules.logistics.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pzhu.mall.modules.logistics.entity.Logistics;
import com.pzhu.mall.modules.logistics.mapper.LogisticsMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 物流查询服务（模拟实现）。
 *
 * <p>审计修复（P2）：原实现返回写死的时间 {@code 2026-07-06 10:00:00} 与固定文案，
 * 与订单真实物流单号/物流公司/发货时间完全脱节。现优先读取 {@code logistics} 表真实
 * {@code company}/{@code trackingNo}/{@code lastTrackInfo}，并以真实发货时间生成发货轨迹；
 * 无物流记录（未发货/脏数据）时才用当前时间生成模拟轨迹兜底。</p>
 */
@Service
public class LogisticsQueryService {

    private static final Logger log = LoggerFactory.getLogger(LogisticsQueryService.class);

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Resource
    private LogisticsMapper logisticsMapper;

    /**
     * 查询物流轨迹（模拟返回 JSON：{status, company, trackingNo, tracks:[{time, desc}]}）。
     */
    public String query(Long orderId) {
        Logistics logistics = null;
        try {
            if (logisticsMapper != null && orderId != null) {
                logistics = logisticsMapper.selectOne(
                        new LambdaQueryWrapper<Logistics>()
                                .eq(Logistics::getOrderId, orderId)
                                .orderByDesc(Logistics::getId)
                                .last("LIMIT 1"));
            }
        } catch (org.springframework.dao.DataAccessException e) {
            log.warn("[物流查询] 读取物流记录失败 orderId={}（降级模拟轨迹）", orderId, e);
        }

        LocalDateTime now = LocalDateTime.now();
        if (logistics == null || (isBlank(logistics.getCompany()) && isBlank(logistics.getTrackingNo()))) {
            // 无物流记录：用当前真实时间生成模拟轨迹（不再写死日期）
            String time = now.format(FMT);
            return "{\"status\":\"查询中\",\"tracks\":[{\"time\":\"" + esc(time)
                    + "\",\"desc\":\"订单已进入配送流程\"}]}";
        }

        // 第7批 P2-8：保留原始公司/单号用于拼接轨迹文案，最后统一 esc，避免双重 JSON 转义
        String rawCompany = logistics.getCompany();
        String rawTrackingNo = logistics.getTrackingNo();
        String company = esc(rawCompany);
        String trackingNo = esc(rawTrackingNo);
        String statusText = statusText(logistics.getStatus());

        LocalDateTime createTime = logistics.getCreateTime();
        LocalDateTime updateTime = logistics.getUpdateTime();
        LocalDateTime latestTime = updateTime != null ? updateTime : (createTime != null ? createTime : now);
        String lastInfo = isBlank(logistics.getLastTrackInfo())
                ? "商家已发货，等待快递揽收" : logistics.getLastTrackInfo();

        // 轨迹：最新在前
        StringBuilder tracks = new StringBuilder();
        tracks.append("{\"time\":\"").append(esc(latestTime.format(FMT))).append("\",\"desc\":\"")
                .append(esc(lastInfo)).append("\"}");

        // 若最近轨迹时间晚于发货时间，再补一条"已发货"轨迹（同一时间戳则不重复）
        if (createTime != null && updateTime != null && updateTime.isAfter(createTime)) {
            tracks.append(",{\"time\":\"").append(esc(createTime.format(FMT)))
                    .append("\",\"desc\":\"").append(esc(shipDesc(rawCompany, rawTrackingNo))).append("\"}");
        }

        return "{\"status\":\"" + esc(statusText) + "\",\"company\":\"" + company
                + "\",\"trackingNo\":\"" + trackingNo
                + "\",\"tracks\":[" + tracks + "]}";
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String shipDesc(String company, String trackingNo) {
        if (isBlank(company) && isBlank(trackingNo)) {
            return "快件已发货";
        }
        return "快件已发货（" + company + " " + trackingNo + "）";
    }

    private static String statusText(Integer status) {
        if (status == null) {
            return "已发货";
        }
        return switch (status) {
            case 0 -> "已发货";
            case 1 -> "运输中";
            case 2 -> "已签收";
            case 3 -> "查询异常";
            default -> "已发货";
        };
    }

    /** 最小 JSON 字符串转义，避免物流公司/轨迹文案中的引号/反斜杠破坏 JSON 结构。 */
    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}