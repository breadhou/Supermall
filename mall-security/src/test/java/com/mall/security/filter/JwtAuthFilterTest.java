package com.mall.security.filter;

import com.mall.security.config.SecurityConfig;
import com.mall.security.utils.JwtUtil;
import com.mall.security.utils.UserContext;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class JwtAuthFilterTest {

    private final JwtAuthFilter filter = new JwtAuthFilter();

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        UserContext.clear();
    }

    @Test
    void shouldSetAuthenticationWhenTokenIsValid() throws Exception {
        String token = JwtUtil.generateAccessToken(1L);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);

        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> {};

        filter.doFilterInternal(request, response, chain);

        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        assertEquals(1L, SecurityContextHolder.getContext().getAuthentication().getPrincipal());

        SecurityContextHolder.clearContext();
    }

    @Test
    void shouldNotSetAuthenticationWhenNoHeader() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> {};

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        SecurityContextHolder.clearContext();
    }

    @Test
    void shouldNotSetAuthenticationWhenTokenIsInvalid() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer this.is.invalid");

        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> {};

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        SecurityContextHolder.clearContext();
    }

    @Test
    void shouldNotSetAuthenticationWhenPrefixIsWrong() throws Exception {
        String token = JwtUtil.generateAccessToken(1L);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "NotBearer " + token);

        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> {};

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        SecurityContextHolder.clearContext();
    }

    @Test
    void shouldClearUserContextWhenFilterChainThrows() {
        String token = JwtUtil.generateAccessToken(42L);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<Long> userIdInChain = new AtomicReference<>();

        FilterChain chain = (req, res) -> {
            userIdInChain.set(UserContext.getUserId());
            throw new RuntimeException("boom");
        };

        assertThrows(RuntimeException.class, () -> filter.doFilterInternal(request, response, chain));
        assertEquals(42L, userIdInChain.get());
        assertNull(UserContext.getUserId());
    }

    @Test
    void securityConfigShouldNotExposeJwtAuthFilterAsBean() {
        for (Method method : SecurityConfig.class.getDeclaredMethods()) {
            if ("jwtAuthFilter".equals(method.getName()) || method.getReturnType() == JwtAuthFilter.class) {
                assertFalse(method.isAnnotationPresent(Bean.class),
                        "JwtAuthFilter must not be declared as a @Bean to avoid global servlet filter registration");
            }
        }
    }
}
