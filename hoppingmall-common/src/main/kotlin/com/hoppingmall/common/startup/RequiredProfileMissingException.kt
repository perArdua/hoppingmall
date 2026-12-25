package com.hoppingmall.common.startup

class RequiredProfileMissingException(activeProfiles: List<String>) : IllegalStateException(
    "Spring profile is missing: neither docker nor k8s is active (active profiles: ${activeProfiles.joinToString(",").ifEmpty { "none" }}). " +
        "Set SPRING_PROFILES_ACTIVE=docker or SPRING_PROFILES_ACTIVE=k8s."
)
