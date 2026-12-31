package com.hoppingmall.payment.grpc

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean
import org.springframework.core.io.ClassPathResource
import java.net.URI
import java.util.Properties

@DisplayName("운영 프로필의 주문·상품 서비스 gRPC 주소")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcClientAddressConfigTest {

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 운영_프로필은_HTTP와_같은_주문_서비스의_gRPC_포트를_평문으로_부른다(profile: String) {
        val properties = propertiesOf(profile)
        val orderServiceHost = URI(properties.getProperty("services.order-service.url")).host

        assertThat(properties.getProperty("$ORDER_SERVICE.address")).isEqualTo("dns:///$orderServiceHost:$ORDER_GRPC_PORT")
        assertThat(properties.getProperty("$ORDER_SERVICE.negotiation-type")).isEqualTo("plaintext")
    }

    @ParameterizedTest
    @CsvSource("docker, product-service", "k8s, product-service.hoppingmall.svc.cluster.local")
    fun 운영_프로필은_상품_서비스를_gRPC_포트로_평문으로_부르고_HTTP_주소는_두지_않는다(profile: String, host: String) {
        val properties = propertiesOf(profile)

        assertThat(properties.getProperty("$PRODUCT_SERVICE.address")).isEqualTo("dns:///$host:$PRODUCT_GRPC_PORT")
        assertThat(properties.getProperty("$PRODUCT_SERVICE.negotiation-type")).isEqualTo("plaintext")
        assertThat(properties.getProperty("services.product-service.url")).isNull()
    }

    private fun propertiesOf(profile: String): Properties = YamlPropertiesFactoryBean()
        .apply { setResources(ClassPathResource("application-$profile.yml")) }
        .getObject()!!

    companion object {
        private const val ORDER_SERVICE = "grpc.client.order-service"
        private const val ORDER_GRPC_PORT = 9094
        private const val PRODUCT_SERVICE = "grpc.client.product-service"
        private const val PRODUCT_GRPC_PORT = 9093
    }
}
