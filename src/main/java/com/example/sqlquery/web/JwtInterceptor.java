package com.example.sqlquery.web;

import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.example.sqlquery.service.TokenBlacklistService;
import com.example.sqlquery.common.UserContext;
import com.example.sqlquery.util.JwtUtil;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public class JwtInterceptor implements HandlerInterceptor {

    private final JwtUtil jwtUtil;
    private final TokenBlacklistService tokenBlacklistService;

    public JwtInterceptor(JwtUtil jwtUtil, TokenBlacklistService tokenBlacklistService) {
        this.jwtUtil = jwtUtil;
        this.tokenBlacklistService = tokenBlacklistService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        // 如果是 OPTIONS 请求，直接放行（前端跨域预检）
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        // 从请求头获取 Token
        String authHeader = request.getHeader("Authorization");

        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            response.setStatus(401);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":401,\"message\":\"未登录或Token缺失\",\"data\":null}");
            return false;
        }

        String token = authHeader.substring(7);

        try {
            // 只验一次签：DecodedJWT 里已经包含全部 claim，
            // 这里传对象而不是字符串，避免 getUserId / getRole 各自再验一遍。
            //
            // ⚠️ 顺序不能反：**先验签、再查黑名单**。两点理由 ——
            // ① 验签是纯 CPU 计算、零 IO；黑名单要打一次 Redis。反过来的话，
            //    任何伪造/过期的 token 都会先把一次 Redis 往返花掉 ——
            //    等于把未认证流量直接放大到 Redis 上。
            // ② 只有验过签，`TokenBlacklistService.contains()` 里那句
            //    「走到这里说明签名已验过且未过期」才成立（它据此选择 fail-open）。
            DecodedJWT jwt = jwtUtil.verifyToken(token);

            if (tokenBlacklistService.contains(token)) {
                response.setStatus(401);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"code\":401,\"message\":\"Token已失效\",\"data\":null}");
                return false;
            }

            UserContext.set(jwtUtil.getUserId(jwt));
            UserContext.setRole(jwtUtil.getRole(jwt));
            return true;
        } catch (JWTVerificationException e) {
            response.setStatus(401);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":401,\"message\":\"Token无效或已过期\",\"data\":null}");
            return false;
        }
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) throws Exception {
        UserContext.clear();
    }
}
