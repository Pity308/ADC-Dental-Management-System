package com.adc.config;

import java.util.Arrays;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import com.adc.application.StaffContext;
import com.adc.application.StaffPrincipal;
import com.adc.application.StaffTokenService;
import com.adc.common.ApiException;
import com.adc.domain.model.UserAccount;
import com.adc.infrastructure.cache.ReadCacheService;
import com.adc.infrastructure.persistence.UserAccountMapper;
import com.fasterxml.jackson.core.type.TypeReference;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 员工端登录闸 + 角色闸 + 账号启用态短期校验。
 * <p>
 * 三道判断，顺序不能反：
 * <ol>
 *   <li>先认人——票解不开就 401；</li>
 *   <li>再查账号是否被总部停用（30s Redis 缓存，停用账号最多 30s 内失效，不再维持 12 小时）；</li>
 *   <li>再认角色——方法或类上写了 {@code @RequireRole} 才比对；</li>
 *   <li><b>全部通过后再写入 {@link StaffContext}</b>：Spring MVC 只会对 {@code preHandle}
 *       返回 {@code true} 的拦截器回调 {@code afterCompletion}；若在抛 403 之前写入 ThreadLocal，
 *       会跳过 {@code afterCompletion} 导致 Tomcat 工作线程残留上一次请求身份。</li>
 * </ol>
 */
@Component
public class StaffAuthInterceptor implements HandlerInterceptor {

    /** 控制器用 {@code @RequestAttribute(StaffAuthInterceptor.PRINCIPAL_ATTR)} 取。 */
    public static final String PRINCIPAL_ATTR = "staffPrincipal";

    private static final TypeReference<Boolean> BOOL_TYPE = new TypeReference<>() {};

    private final StaffTokenService tokens;
    private final UserAccountMapper accounts;
    private final ReadCacheService cache;

    @Autowired
    public StaffAuthInterceptor(StaffTokenService tokens,
                                @Autowired(required = false) UserAccountMapper accounts,
                                @Autowired(required = false) ReadCacheService cache) {
        this.tokens = tokens;
        this.accounts = accounts;
        this.cache = cache == null ? ReadCacheService.disabled() : cache;
    }

    public StaffAuthInterceptor(StaffTokenService tokens) {
        this(tokens, null, null);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // 防御性清理：避免上一次异常链路残留任何上下文
        StaffContext.clear();
        if (!(handler instanceof HandlerMethod method)) {
            return true; // 静态资源、错误页等
        }
        if (method.hasMethodAnnotation(PublicApi.class)
                || method.getBeanType().isAnnotationPresent(PublicApi.class)) {
            return true;
        }

        StaffPrincipal principal = tokens.parse(request.getHeader("Authorization"));

        if (accounts != null) {
            Boolean enabled = cache.getOrLoad(
                    "adc:cache:staff-enabled:" + principal.employeeId(),
                    BOOL_TYPE,
                    30,
                    () -> {
                        UserAccount ua = accounts.findByEmployeeId(principal.employeeId());
                        return ua != null && ua.isEnabled();
                    }
            );
            if (!Boolean.TRUE.equals(enabled)) {
                throw ApiException.forbidden("该员工账号已停用或不存在，请联系总部管理员");
            }
        }

        RequireRole required = method.getMethodAnnotation(RequireRole.class);
        if (required == null) {
            required = method.getBeanType().getAnnotation(RequireRole.class);
        }
        if (required != null && Arrays.stream(required.value()).noneMatch(r -> r.equals(principal.roleCode()))) {
            throw ApiException.forbidden(
                    "当前角色（" + roleName(principal.roleCode()) + "）无权执行该操作，请切换到对应工作台");
        }

        request.setAttribute(PRINCIPAL_ATTR, principal);
        // 确认放行返回 true 后再放进 ThreadLocal，保证 afterCompletion 必然配对清理
        StaffContext.set(principal);
        return true;
    }

    /** 请求结束必须清掉，否则 Tomcat 复用线程时会把上一个人的身份带给下一个请求。 */
    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        StaffContext.clear();
    }

    private static String roleName(String roleCode) {
        return switch (roleCode) {
            case UserAccount.ROLE_RECEPTIONIST -> "前台接待员";
            case UserAccount.ROLE_DENTIST -> "牙医";
            case UserAccount.ROLE_ADMIN -> "总部管理者";
            default -> roleCode;
        };
    }
}
