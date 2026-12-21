package com.pzhu.mall;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 全链路集成测试（HTTP 级端到端，真实 MySQL + Redis）。
 *
 * <p>覆盖三端角色完整业务闭环：
 * 注册登录 → 浏览 → 加购 → 下单 → 支付 → 查看推荐 → 查看统计 → 售后。
 * 服务编排级主链路另有 {@link MainChainIntegrationTest}（Mock 持久层，随常规
 * {@code mvn test} 执行）；本类经 MockMvc 走真实 HTTP 契约与真实数据库，
 * 是答辩演示前在真实环境关闭的最后一项验证。
 *
 * <p>运行方式（需本地 MySQL + Redis，且 mall_test 库已导入 V1..V6 与演示种子）：
 * <pre>mvn test -Dtest=FullChainIntegrationTest -Dfullchain.enabled=true</pre>
 * 未传 {@code -Dfullchain.enabled=true} 时整类跳过，CI 的 {@code mvn verify}
 * 不依赖外部基础设施。数据库连接见 {@code application-fullchain.yml}
 * （密码经 DB_PASSWORD / REDIS_PASSWORD 环境变量注入）。
 */
@EnabledIfSystemProperty(named = "fullchain.enabled", matches = "true")
@SpringBootTest(classes = MallApplication.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("fullchain")
class FullChainIntegrationTest {

    private static final String PASSWORD = "Test1234";
    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String RUN = String.valueOf(System.currentTimeMillis());

    @Autowired
    private MockMvc mvc;

    private final ObjectMapper json = new ObjectMapper();

    // ==================== 基础工具 ====================

    private JsonNode call(MockHttpServletRequestBuilder builder, String token, Object body) throws Exception {
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        }
        String text = mvc.perform(builder).andReturn().getResponse().getContentAsString();
        return json.readTree(text);
    }

    private JsonNode ok(JsonNode resp, String what) {
        assertEquals(0, resp.path("code").asInt(-1), what + " 应成功，实际响应: " + resp);
        return resp.path("data");
    }

    private JsonNode getOk(String url, String token, String what) throws Exception {
        return ok(call(get(url), token, null), what);
    }

    private JsonNode postOk(String url, String token, Object body, String what) throws Exception {
        return ok(call(post(url), token, body), what);
    }

    private Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private String uniquePhone() {
        return "138" + String.format("%08d", (System.nanoTime() / 1000) % 100_000_000);
    }

    /** 注册新消费者并登录，返回 {username, token, userId}。 */
    private Map<String, Object> newConsumer(String prefix) throws Exception {
        String username = prefix + "_" + RUN + "_" + SEQ.incrementAndGet();
        JsonNode reg = ok(call(post("/api/auth/register"), null, body(
                "username", username, "password", PASSWORD, "nickname", "全链路" + username,
                "phone", uniquePhone(), "role", 1)), "注册 " + username);
        JsonNode login = ok(call(post("/api/auth/login"), null,
                body("username", username, "password", PASSWORD)), "登录 " + username);
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("username", username);
        ctx.put("token", login.path("token").asText());
        ctx.put("userId", reg.path("userId").asText(login.path("userId").asText()));
        return ctx;
    }

    private String adminToken() throws Exception {
        return ok(call(post("/api/auth/login"), null,
                body("username", "admin", "password", "Admin@2026")), "管理员登录").path("token").asText();
    }

    private String token(Map<String, Object> ctx) {
        return (String) ctx.get("token");
    }

    private long firstSkuId(String token, long productId) throws Exception {
        JsonNode detail = getOk("/api/products/" + productId, token, "商品详情 " + productId);
        return detail.path("skuList").get(0).path("id").asLong();
    }

    private long createAddress(String token) throws Exception {
        JsonNode data = postOk("/api/user/addresses", token, body(
                "receiver", "全链路测试", "phone", "13800138000", "province", "广东省",
                "city", "深圳市", "district", "南山区", "detail", "科技园路1号", "isDefault", 1), "新增收货地址");
        return data.asLong();
    }

    /** 注册 → 管理员分配商家角色 → 入驻申请 → 审核通过，返回商家上下文。 */
    private Map<String, Object> newMerchant(String prefix) throws Exception {
        Map<String, Object> user = newConsumer(prefix);
        String admin = adminToken();
        ok(call(put("/api/admin/users/" + user.get("userId") + "/role"), admin, body("role", 2)), "分配商家角色");
        JsonNode login = ok(call(post("/api/auth/login"), null,
                body("username", user.get("username"), "password", PASSWORD)), "商家重新登录");
        String merchantToken = login.path("token").asText();
        JsonNode apply = postOk("/api/merchant/shop/apply", merchantToken, body(
                "name", "全链路店铺" + RUN + SEQ.incrementAndGet(), "contactName", "全链路",
                "contactPhone", uniquePhone(), "licenseNo", "LIC-" + RUN + "-" + SEQ.get(),
                "licenseImage", "/images/p100.jpg", "applyReason", "全链路集成测试"), "入驻申请");
        long shopId = apply.path("shopId").asLong();
        ok(call(put("/api/admin/shops/" + shopId + "/audit"), admin,
                body("approved", true, "reason", "全链路测试审核")), "店铺审核");
        Map<String, Object> ctx = new LinkedHashMap<>(user);
        ctx.put("token", merchantToken);
        ctx.put("shopId", shopId);
        return ctx;
    }

    /** 商家发布带 SKU 的商品并经管理员审核上架，返回 productId。 */
    private long publishProduct(String merchantToken) throws Exception {
        JsonNode created = postOk("/api/merchant/products", merchantToken, body(
                "categoryId", 1, "name", "全链路商品" + RUN + SEQ.incrementAndGet(),
                "mainImage", "https://example.com/p.jpg", "images", "[\"https://example.com/p1.jpg\"]",
                "detail", "全链路集成测试商品", "price", 88, "originalPrice", 100, "stock", 500,
                "skus", java.util.List.of(body("specJson", "{\"规格\":\"标准\"}", "price", 88, "stock", 500))),
                "发布商品");
        long productId = created.path("id").asLong();
        ok(call(put("/api/admin/products/" + productId + "/audit"), adminToken(),
                body("approved", true)), "商品审核");
        return productId;
    }

    /** 消费者对指定商品下单并模拟支付，返回 orderId。 */
    private long buyAndPay(Map<String, Object> consumer, long productId) throws Exception {
        long addressId = createAddress(token(consumer));
        long skuId = firstSkuId(token(consumer), productId);
        JsonNode orders = postOk("/api/orders", token(consumer), body(
                "addressId", addressId,
                "productItems", java.util.List.of(body("productId", productId, "skuId", skuId, "quantity", 1)),
                "usePoints", false, "requestId", "fc-" + RUN + "-" + SEQ.incrementAndGet()), "下单");
        long orderId = orders.get(0).path("orderId").asLong();
        postOk("/api/orders/" + orderId + "/pay", token(consumer), body("payType", 2), "模拟支付");
        return orderId;
    }

    // ==================== 消费者端全链路 ====================

    /** TC-01: 消费者注册 → 登录 → 获取个人信息 */
    @Test
    void tc01_consumer_register_login_profile() throws Exception {
        Map<String, Object> consumer = newConsumer("fc_auth");
        JsonNode profile = getOk("/api/user/profile", token(consumer), "获取个人信息");
        assertEquals(consumer.get("username"), profile.path("username").asText());
        assertTrue(profile.path("id").asLong() > 0, "个人信息应含用户 id");
    }

    /** TC-02: 消费者浏览商品列表 → 搜索 → 查看详情 → 查看评价 */
    @Test
    void tc02_consumer_browse_search_detail_reviews() throws Exception {
        JsonNode list = getOk("/api/products?pageNum=1&pageSize=10", null, "商品列表");
        assertTrue(list.path("total").asLong() > 0, "商品列表应有种子商品");
        JsonNode search = getOk("/api/products/search?keyword=Laptop&pageNum=1&pageSize=10", null, "搜索商品");
        assertTrue(search.path("total").asLong() > 0, "搜索 Laptop 应有结果");
        JsonNode detail = getOk("/api/products/101", null, "商品详情");
        assertEquals(101, detail.path("id").asLong());
        assertTrue(detail.path("skuList").size() > 0, "详情应含 SKU 列表");
        JsonNode reviews = getOk("/api/products/100/reviews", null, "商品评价");
        assertTrue(reviews.has("total") || reviews.isArray(), "评价应返回分页或列表");
        JsonNode rating = getOk("/api/products/100/rating", null, "商品评分");
        assertTrue(rating.has("reviewCount"), "评分应含 reviewCount");
    }

    /** TC-03: 消费者加购 → 查看购物车 → 提交订单 → 模拟支付 → 查看订单 */
    @Test
    void tc03_consumer_cart_order_pay() throws Exception {
        Map<String, Object> consumer = newConsumer("fc_cart");
        long skuId = firstSkuId(token(consumer), 101);
        postOk("/api/cart", token(consumer), body("productId", 101, "skuId", skuId, "quantity", 2), "加入购物车");
        JsonNode cart = getOk("/api/cart", token(consumer), "购物车列表");
        assertTrue(cart.size() > 0, "购物车应有刚加入的商品");
        long cartItemId = cart.get(0).path("id").asLong();
        long addressId = createAddress(token(consumer));
        JsonNode orders = postOk("/api/orders", token(consumer), body(
                "addressId", addressId, "cartItemIds", java.util.List.of(cartItemId),
                "usePoints", false, "requestId", "fc-cart-" + RUN + "-" + SEQ.incrementAndGet()), "购物车结算下单");
        long orderId = orders.get(0).path("orderId").asLong();
        postOk("/api/orders/" + orderId + "/pay", token(consumer), body("payType", 2), "模拟支付");
        JsonNode paid = getOk("/api/orders?status=1", token(consumer), "已支付订单列表");
        boolean found = false;
        for (JsonNode o : paid) {
            if (o.path("orderId").asLong() == orderId) found = true;
        }
        assertTrue(found, "已支付列表应包含刚支付的订单");
        JsonNode detail = getOk("/api/orders/" + orderId, token(consumer), "订单详情");
        assertTrue(detail.path("items").size() > 0, "订单详情应含 items");
    }

    /** TC-04: 消费者评价订单 → 查看推荐 */
    @Test
    void tc04_consumer_review_recommend() throws Exception {
        Map<String, Object> merchant = newMerchant("fc_revm");
        long productId = publishProduct(token(merchant));
        Map<String, Object> consumer = newConsumer("fc_rev");
        long orderId = buyAndPay(consumer, productId);
        ok(call(put("/api/merchant/orders/" + orderId + "/ship"), token(merchant),
                body("logisticsCompany", "顺丰速运", "trackingNo", "SF" + RUN + SEQ.incrementAndGet())), "商家发货");
        ok(call(put("/api/orders/" + orderId + "/confirm"), token(consumer), null), "确认收货");
        JsonNode detail = getOk("/api/orders/" + orderId, token(consumer), "订单详情");
        long orderItemId = detail.path("items").get(0).path("id").asLong();
        postOk("/api/orders/" + orderItemId + "/review", token(consumer),
                body("rating", 5, "content", "全链路评价：质量不错"), "评价订单项");
        JsonNode guess = getOk("/api/recommend/guess-you-like?num=10", token(consumer), "猜你喜欢");
        assertTrue(guess.isArray(), "猜你喜欢应返回数组");
        JsonNode similar = getOk("/api/recommend/similar/100?num=5", null, "相似商品");
        assertTrue(similar.isArray(), "相似商品应返回数组");
    }

    /** TC-05: 消费者售后申请 */
    @Test
    void tc05_consumer_refund() throws Exception {
        Map<String, Object> consumer = newConsumer("fc_ref");
        long orderId = buyAndPay(consumer, 102);
        JsonNode detail = getOk("/api/orders/" + orderId, token(consumer), "订单详情");
        postOk("/api/orders/" + orderId + "/refund", token(consumer), body(
                "type", 1, "orderItemId", null, "reason", "全链路测试退款",
                "amount", detail.path("payAmount").asDouble()), "申请退款");
        JsonNode after = getOk("/api/orders/" + orderId, token(consumer), "退款后订单详情");
        assertEquals(6, after.path("status").asInt(), "申请退款后订单应进入退款中(6)");
    }

    // ==================== 商家端全链路 ====================

    /** TC-06: 商家入驻申请 → 查看申请状态 */
    @Test
    void tc06_merchant_apply_shop() throws Exception {
        Map<String, Object> user = newConsumer("fc_apply");
        String admin = adminToken();
        ok(call(put("/api/admin/users/" + user.get("userId") + "/role"), admin, body("role", 2)), "分配商家角色");
        JsonNode login = ok(call(post("/api/auth/login"), null,
                body("username", user.get("username"), "password", PASSWORD)), "商家登录");
        String merchantToken = login.path("token").asText();
        JsonNode apply = postOk("/api/merchant/shop/apply", merchantToken, body(
                "name", "全链路待审店铺" + RUN + SEQ.incrementAndGet(), "contactName", "张三",
                "contactPhone", uniquePhone(), "licenseNo", "LIC-FC-" + RUN + "-" + SEQ.get(),
                "licenseImage", "/images/p100.jpg", "applyReason", "经营电子产品"), "入驻申请");
        assertTrue(apply.path("shopId").asLong() > 0, "入驻申请应返回 shopId");
        JsonNode status = getOk("/api/merchant/shop/apply-status", merchantToken, "查询申请状态");
        assertTrue(status.path("hasApplied").asBoolean(), "应显示已申请");
        assertEquals(0, status.path("status").asInt(), "新申请应为待审核(0)");
    }

    /** TC-07: 商家发布商品 → 查看订单 → 发货 */
    @Test
    void tc07_merchant_product_order_ship() throws Exception {
        Map<String, Object> merchant = newMerchant("fc_shipm");
        long productId = publishProduct(token(merchant));
        JsonNode products = getOk("/api/merchant/products?pageNum=1&pageSize=10", token(merchant), "商家商品列表");
        assertTrue(products.path("total").asLong() > 0, "商家商品列表应包含刚发布的商品");
        Map<String, Object> consumer = newConsumer("fc_ship");
        long orderId = buyAndPay(consumer, productId);
        JsonNode orders = getOk("/api/merchant/orders?status=1", token(merchant), "商家订单列表");
        boolean found = false;
        for (JsonNode o : orders.path("records")) {
            if (o.path("orderId").asLong() == orderId) found = true;
        }
        assertTrue(found, "商家订单列表应包含待发货订单");
        ok(call(put("/api/merchant/orders/" + orderId + "/ship"), token(merchant),
                body("logisticsCompany", "顺丰速运", "trackingNo", "SF" + RUN + SEQ.incrementAndGet())), "商家发货");
        JsonNode detail = getOk("/api/orders/" + orderId, token(consumer), "发货后订单详情");
        assertEquals(2, detail.path("status").asInt(), "发货后订单应为已发货(2)");
    }

    /** TC-08: 商家查看统计 */
    @Test
    void tc08_merchant_statistics() throws Exception {
        Map<String, Object> merchant = newMerchant("fc_statm");
        long productId = publishProduct(token(merchant));
        Map<String, Object> consumer = newConsumer("fc_stat");
        buyAndPay(consumer, productId);
        JsonNode sales = getOk("/api/merchant/statistics/sales?startDate=2026-01-01&endDate=2026-12-31&granularity=day",
                token(merchant), "销售趋势");
        assertTrue(sales.path("trend").isArray(), "销售统计应含 trend 数组");
        JsonNode top = getOk("/api/merchant/statistics/top-products", token(merchant), "热销商品");
        assertTrue(top.isArray(), "热销商品应返回数组");
    }

    // ==================== 管理员端全链路 ====================

    /** TC-09: 管理员审核商家 → 审核商品 → 查看数据看板 */
    @Test
    void tc09_admin_audit_dashboard() throws Exception {
        String admin = adminToken();
        // 造一个待审核店铺
        Map<String, Object> user = newConsumer("fc_adm");
        ok(call(put("/api/admin/users/" + user.get("userId") + "/role"), admin, body("role", 2)), "分配商家角色");
        JsonNode login = ok(call(post("/api/auth/login"), null,
                body("username", user.get("username"), "password", PASSWORD)), "商家登录");
        String merchantToken = login.path("token").asText();
        JsonNode apply = postOk("/api/merchant/shop/apply", merchantToken, body(
                "name", "全链路审核店铺" + RUN + SEQ.incrementAndGet(), "contactName", "李四",
                "contactPhone", uniquePhone(), "licenseNo", "LIC-ADM-" + RUN + "-" + SEQ.get(),
                "licenseImage", "/images/p100.jpg", "applyReason", "管理员审核测试"), "入驻申请");
        long shopId = apply.path("shopId").asLong();
        JsonNode pendingShops = getOk("/api/admin/shops?status=0&pageNum=1&pageSize=50", admin, "待审核店铺列表");
        assertTrue(pendingShops.path("total").asLong() > 0, "待审核列表应有店铺");
        ok(call(put("/api/admin/shops/" + shopId + "/audit"), admin,
                body("approved", true, "reason", "全链路审核通过")), "审核店铺通过");
        // 发布商品 → 待审核列表 → 审核通过
        JsonNode created = postOk("/api/merchant/products", merchantToken, body(
                "categoryId", 1, "name", "全链路待审商品" + RUN + SEQ.incrementAndGet(),
                "mainImage", "https://example.com/p.jpg", "images", "[\"https://example.com/p1.jpg\"]",
                "detail", "管理员审核测试商品", "price", 66, "originalPrice", 88, "stock", 100,
                "skus", java.util.List.of(body("specJson", "{\"规格\":\"标准\"}", "price", 66, "stock", 100))),
                "发布待审商品");
        long productId = created.path("id").asLong();
        JsonNode pendingProducts = getOk("/api/admin/products?status=2&pageNum=1&pageSize=50", admin, "商品审核列表");
        assertTrue(pendingProducts.path("total").asLong() > 0, "商品审核列表应有待审商品");
        ok(call(put("/api/admin/products/" + productId + "/audit"), admin,
                body("approved", true, "reason", "")), "审核商品通过");
        JsonNode dashboard = getOk("/api/admin/dashboard", admin, "数据看板");
        assertTrue(dashboard.has("gmv") || dashboard.has("orderCount"), "看板应含核心指标");
        JsonNode detailStats = getOk("/api/admin/dashboard/statistics/detail?startDate=2026-01-01&endDate=2026-12-31",
                admin, "详细统计");
        assertNotNull(detailStats, "详细统计应有返回");
    }

    /** TC-10: 管理员营销管理 → 操作日志 */
    @Test
    void tc10_admin_marketing_logs() throws Exception {
        String admin = adminToken();
        JsonNode coupons = getOk("/api/admin/coupons", admin, "优惠券列表");
        assertTrue(coupons.isArray() || coupons.has("total"), "优惠券列表应返回列表或分页");
        postOk("/api/admin/coupons", admin, body(
                "name", "全链路优惠券" + RUN + SEQ.incrementAndGet(), "type", 2,
                "discountRule", "{\"threshold\":100,\"discount\":20}",
                "validFrom", "2026-01-01T00:00:00", "validTo", "2027-12-31T23:59:59",
                "stock", 100), "创建优惠券");
        JsonNode promotions = getOk("/api/admin/promotions", admin, "促销活动列表");
        assertTrue(promotions.isArray() || promotions.has("total"), "促销列表应返回列表或分页");
        JsonNode logs = getOk("/api/admin/system/logs?pageNum=1&pageSize=10", admin, "操作日志");
        assertTrue(logs.has("total") || logs.isArray(), "操作日志应返回分页或列表");
        assertFalse(logs.isNull(), "操作日志不应为空响应");
    }
}
