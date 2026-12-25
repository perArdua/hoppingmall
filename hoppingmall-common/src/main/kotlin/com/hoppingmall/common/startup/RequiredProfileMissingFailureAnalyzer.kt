package com.hoppingmall.common.startup

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer
import org.springframework.boot.diagnostics.FailureAnalysis

class RequiredProfileMissingFailureAnalyzer : AbstractFailureAnalyzer<RequiredProfileMissingException>() {

    override fun analyze(rootFailure: Throwable, cause: RequiredProfileMissingException): FailureAnalysis =
        FailureAnalysis(cause.message, null, cause)
}
