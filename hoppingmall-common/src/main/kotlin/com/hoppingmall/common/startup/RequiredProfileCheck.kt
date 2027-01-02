package com.hoppingmall.common.startup

import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.Profiles

class RequiredProfileCheck : ApplicationContextInitializer<ConfigurableApplicationContext> {

    override fun initialize(applicationContext: ConfigurableApplicationContext) {
        val environment = applicationContext.environment
        if (!environment.acceptsProfiles(REQUIRED_PROFILES)) {
            throw RequiredProfileMissingException(environment.activeProfiles.toList())
        }
    }

    companion object {
        private val REQUIRED_PROFILES = Profiles.of("docker | k8s")
    }
}
