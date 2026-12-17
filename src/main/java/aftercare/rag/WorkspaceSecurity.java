package aftercare.rag;

import java.io.IOException;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
class WorkspaceSecurity {
    @Bean
    PasswordEncoder passwords() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, WorkspaceStore store) throws Exception {
        return http
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/", "/index.html", "/servicemind.svg", "/workspace.css", "/workspace.js",
                                "/account.js", "/administration.js", "/tickets.js", "/operations.js", "/api/session").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/setup", "/login").permitAll()
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/documents", "/api/documents/{id}/strategy").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.DELETE, "/api/documents/{id}").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, ex) -> problem(response, 401, "请登录"))
                        .accessDeniedHandler((request, response, ex) -> problem(response, 403, "权限不足或会话已失效")))
                .requestCache(cache -> cache.disable())
                .formLogin(form -> form.loginPage("/").loginProcessingUrl("/login")
                        .successHandler((request, response, auth) -> {
                            store.audit(auth.getName(), "LOGIN", "", true);
                            response.setStatus(204);
                        })
                        .failureHandler((request, response, ex) -> {
                            store.audit(request.getParameter("username"), "LOGIN", "", false);
                            problem(response, 401, "账号或密码错误，或账号已停用");
                        }))
                .logout(logout -> logout.logoutSuccessHandler((request, response, auth) -> {
                    if (auth != null) {
                        store.audit(auth.getName(), "LOGOUT", "", true);
                    }
                    response.setStatus(204);
                }))
                .addFilterAfter(new CurrentAccountFilter(store), SecurityContextHolderFilter.class)
                .build();
    }

    private static void problem(HttpServletResponse response, int status, String detail) throws IOException {
        response.setStatus(status);
        response.setContentType("application/problem+json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"detail\":\"" + detail + "\"}");
    }

    private static final class CurrentAccountFilter extends OncePerRequestFilter {
        private final WorkspaceStore store;

        private CurrentAccountFilter(WorkspaceStore store) {
            this.store = store;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            var auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.getPrincipal() instanceof WorkspaceStore.AccountPrincipal account
                    && !store.current(account)) {
                SecurityContextHolder.clearContext();
                var session = request.getSession(false);
                if (session != null) {
                    session.invalidate();
                }
            }
            chain.doFilter(request, response);
        }
    }
}
