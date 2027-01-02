package com.hoppingmall.product.grpc

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean
import org.springframework.core.io.ClassPathResource

@DisplayName("운영 프로필의 gRPC 주소")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcClientAddressConfigTest {

    @ParameterizedTest
    @CsvSource(
        "docker, order-service, dns:///order-service:9094",
        "k8s, order-service, dns:///order-service.hoppingmall.svc.cluster.local:9094",
        "docker, user-service, dns:///user-service:9082",
        "k8s, user-service, dns:///user-service.hoppingmall.svc.cluster.local:9082"
    )
    fun 운영_프로필은_부르는_서비스의_gRPC_포트를_평문으로_부른다(profile: String, service: String, address: String) {
        val properties = YamlPropertiesFactoryBean()
            .apply { setResources(ClassPathResource("application-$profile.yml")) }
            .getObject()!!

        assertThat(properties.getProperty("grpc.client.$service.address")).isEqualTo(address)
        assertThat(properties.getProperty("grpc.client.$service.negotiation-type")).isEqualTo("plaintext")
    }
}
