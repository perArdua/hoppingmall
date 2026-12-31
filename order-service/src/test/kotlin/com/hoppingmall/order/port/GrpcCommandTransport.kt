package com.hoppingmall.order.port

import com.hoppingmall.common.grpc.GrpcClientCallConfig
import com.hoppingmall.common.grpc.GrpcClientKeepAliveConfig
import com.hoppingmall.common.grpc.GrpcClientRequestContextConfig
import com.hoppingmall.order.grpc.GrpcInventoryCommandAdapter
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import net.devh.boot.grpc.client.channelfactory.GrpcChannelFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource

@TestConfiguration(proxyBeanMethods = false)
@ImportAutoConfiguration(PropertyPlaceholderAutoConfiguration::class, GrpcClientAutoConfiguration::class)
@Import(
    HttpCommandTransport::class,
    GrpcClientCallConfig::class,
    GrpcClientKeepAliveConfig::class,
    GrpcClientRequestContextConfig::class,
    HttpInventoryCommandAdapter::class,
    GrpcInventoryCommandAdapter::class
)
class GrpcCommandTransport {

    @Bean
    @Primary
    fun grpcPortFailureReader(@Qualifier("portFailureReader") httpReader: PortFailureReader): PortFailureReader =
        GrpcPortFailureReader(httpReader)

    companion object {
        @Bean
        @JvmStatic
        fun inventoryCallee(channelFactory: ObjectProvider<GrpcChannelFactory>): GrpcCommandCallee =
            GrpcCommandCallee { channelFactory.getObject().createChannel("product-service") }

        @Bean
        @JvmStatic
        fun inventoryCalleeAddress(inventoryCallee: GrpcCommandCallee, environment: ConfigurableEnvironment) =
            BeanFactoryPostProcessor {
                environment.propertySources.addFirst(
                    MapPropertySource(
                        "inventoryCalleeAddress",
                        mapOf(
                            "grpc.client.product-service.address" to inventoryCallee.grpcAddress,
                            "services.product-service.url" to inventoryCallee.httpUrl
                        )
                    )
                )
            }
    }
}
