package com.hoppingmall.settlement.config

import com.hoppingmall.common.config.BaseSecurityConfig
import com.hoppingmall.common.config.InternalTokenFilter
import com.hoppingmall.common.config.GatewayHeaderAuthenticationFilter
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.web.SecurityFilterChain

@Configuration
@EnableWebSecurity
class SecurityConfig(
    gatewayHeaderAuthenticationFilter: GatewayHeaderAuthenticationFilter,
    internalTokenFilter: InternalTokenFilter,
    private val forbiddenAccessDeniedHandler: ForbiddenAccessDeniedHandler
) : BaseSecurityConfig(gatewayHeaderAuthenticationFilter, internalTokenFilter) {

    @Bean
    fun securityFilterChain(http: HttpSecurity): SecurityFilterChain {
        return configureBase(http)
            .exceptionHandling { it.accessDeniedHandler(forbiddenAccessDeniedHandler) }
            .build()
    }

    override fun configureServiceEndpoints(
        auth: AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry
    ) {
        auth
            .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
            .requestMatchers("/api/v1/seller/**").hasRole("SELLER")
    }
}
