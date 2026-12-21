package com.pzhu.mall.security;

import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Before;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;

@Aspect
@Component
// 审计修复（P2）：鉴权切面必须严格先于 @Transactional 执行，
// 否则无权请求会先开启事务再抛 403，浪费连接池并可能留下空事务
// 注意：不能用 HIGHEST_PRECEDENCE——AspectJ @Before 通知内部依赖
// ExposeInvocationInterceptor 先行建立 MethodInvocation 上下文，
// 同序竞争时本切面排到其前面会抛 "No MethodInvocation found"，
// 导致所有 @RequireRole 接口 500。+1 仍是业务切面中最先执行，
// 且远在事务拦截器（LOWEST_PRECEDENCE）之前。
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RoleCheckAspect {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RoleCheckAspect.class);

    @Before("@within(com.pzhu.mall.security.RequireRole) || @annotation(com.pzhu.mall.security.RequireRole)")
    public void checkRole(JoinPoint joinPoint) {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();

        RequireRole requireRole = method.getAnnotation(RequireRole.class);
        if (requireRole == null) {
            requireRole = joinPoint.getTarget().getClass().getAnnotation(RequireRole.class);
        }
        if (requireRole == null) return;

        Integer currentRole = LoginUserContext.getCurrentRole();
        if (currentRole == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }

        for (int allowedRole : requireRole.value()) {
            // M-23 修复：显式拆箱比较，避免 Integer == int 隐式拆箱的阅读歧义
            if (currentRole.intValue() == allowedRole) return;
        }

        throw new BusinessException(ErrorCode.FORBIDDEN);
    }
}
