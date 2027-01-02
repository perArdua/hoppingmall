package com.hoppingmall.user.grpc

import com.hoppingmall.user.domain.repository.MembershipRepository
import com.hoppingmall.user.domain.repository.SellerRepository
import io.opentelemetry.api.OpenTelemetry
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.service.GrpcServiceDiscoverer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import java.util.function.Supplier

@DisplayName("gRPC 서버에 등록되는 user-service의 서비스")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcServiceRegistrationTest {

    private val contextRunner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(GrpcServerAutoConfiguration::class.java))
        .withPropertyValues("internal.service.token=test-internal-token")
        .withBean(OpenTelemetry::class.java, Supplier { OpenTelemetry.noop() })
        .withBean(MembershipRepository::class.java, Supplier { mock<MembershipRepository>() })
        .withBean(SellerRepository::class.java, Supplier { mock<SellerRepository>() })
        .withInitializer { context ->
            ClassPathBeanDefinitionScanner(context as BeanDefinitionRegistry).scan("com.hoppingmall.user.grpc")
        }

    @Test
    fun 컴포넌트_스캔으로_찾은_멤버십과_판매자_조회_서비스를_gRPC_서버가_등록한다() {
        contextRunner.run { context ->
            assertThat(context).hasNotFailed()
            val services = context.getBean(GrpcServiceDiscoverer::class.java).findGrpcServices()

            assertThat(services.map { it.definition.serviceDescriptor.name }).containsExactlyInAnyOrder(
                "hoppingmall.membership.MembershipQueryService",
                "hoppingmall.seller.SellerQueryService"
            )
        }
    }
}
