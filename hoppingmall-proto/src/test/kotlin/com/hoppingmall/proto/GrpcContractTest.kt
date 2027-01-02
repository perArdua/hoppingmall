package com.hoppingmall.proto

import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Descriptors.EnumDescriptor
import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Descriptors.FileDescriptor
import com.google.protobuf.Descriptors.ServiceDescriptor
import com.hoppingmall.order.grpc.OrderCommand
import com.hoppingmall.order.grpc.OrderQuery
import com.hoppingmall.payment.grpc.PaymentCommand
import com.hoppingmall.payment.grpc.PaymentQuery
import com.hoppingmall.product.grpc.InventoryCommand
import com.hoppingmall.product.grpc.ProductQuery
import com.hoppingmall.product.grpc.ProductStatisticsCommand
import com.hoppingmall.reservation.grpc.ReservationLink
import com.hoppingmall.user.grpc.MembershipQuery
import com.hoppingmall.user.grpc.SellerQuery
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import java.io.File

@DisplayName("gRPC 계약 목록")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcContractTest {

    private val files: List<FileDescriptor> = listOf(
        InventoryCommand.getDescriptor(),
        MembershipQuery.getDescriptor(),
        OrderCommand.getDescriptor(),
        OrderQuery.getDescriptor(),
        PaymentCommand.getDescriptor(),
        PaymentQuery.getDescriptor(),
        ProductQuery.getDescriptor(),
        ProductStatisticsCommand.getDescriptor(),
        ReservationLink.getDescriptor(),
        SellerQuery.getDescriptor()
    )

    @Test
    fun 모듈의_proto_파일은_모두_계약_목록과_견주는_대상이다() {
        val protoRoot = File("src/main/proto")
        val sources = protoRoot.walkTopDown()
            .filter { it.isFile && it.extension == "proto" }
            .map { it.relativeTo(protoRoot).invariantSeparatorsPath }
            .toList()
        val checked = files.map { it.name }

        assertThat(checked)
            .withFailMessage {
                "src/main/proto 의 proto 파일과 이 테스트가 디스크립터를 읽는 파일이 다르다.\n" +
                    "  proto 파일: ${sources.sorted()}\n" +
                    "  견주는 파일: ${checked.sorted()}\n" +
                    "proto 파일을 더했으면 이 테스트의 files 에 그 파일의 디스크립터를 더하고, " +
                    "그 파일의 서비스와 메시지를 계약 목록($LISTING_PATH)에 더한다"
            }
            .containsExactlyInAnyOrderElementsOf(sources)
    }

    @Test
    fun 생성된_디스크립터는_계약_목록과_같다() {
        val listed = listedLines()
        val generated = files.flatMap(::contractLines).toSet()
        val changedOrRemoved = listed - generated
        val unlisted = generated - listed

        assertThat(changedOrRemoved + unlisted)
            .withFailMessage { differenceMessage(changedOrRemoved, unlisted) }
            .isEmpty()
    }

    private fun listedLines(): Set<String> =
        checkNotNull(javaClass.getResourceAsStream("/grpc-contract.txt")) { "계약 목록($LISTING_PATH)이 없다" }
            .bufferedReader(Charsets.UTF_8)
            .useLines { lines -> lines.map(String::trim).filter(String::isNotEmpty).toSet() }

    private fun contractLines(file: FileDescriptor): List<String> =
        file.services.flatMap(::serviceLines) +
            file.messageTypes.flatMap(::messageLines) +
            file.enumTypes.flatMap(::enumLines)

    private fun serviceLines(service: ServiceDescriptor): List<String> =
        listOf("service ${service.fullName}") + service.methods.map { method ->
            val request = (if (method.isClientStreaming) "stream " else "") + method.inputType.fullName
            val response = (if (method.isServerStreaming) "stream " else "") + method.outputType.fullName
            "rpc ${service.fullName}/${method.name}($request) returns ($response)"
        }

    private fun messageLines(message: Descriptor): List<String> {
        val proto = message.toProto()
        return listOf("message ${message.fullName}") +
            message.fields.map { field ->
                "field ${message.fullName}.${field.name} = ${field.number} ${label(field)} ${type(field)}${oneof(field)}"
            } +
            proto.reservedRangeList.map { "reserved ${message.fullName} ${numbers(it.start, it.end - 1)}" } +
            proto.reservedNameList.map { "reserved ${message.fullName} \"$it\"" } +
            message.nestedTypes.flatMap(::messageLines) +
            message.enumTypes.flatMap(::enumLines)
    }

    private fun enumLines(enumType: EnumDescriptor): List<String> {
        val proto = enumType.toProto()
        return listOf("enum ${enumType.fullName}") +
            enumType.values.map { "value ${enumType.fullName}.${it.name} = ${it.number}" } +
            proto.reservedRangeList.map { "reserved ${enumType.fullName} ${numbers(it.start, it.end)}" } +
            proto.reservedNameList.map { "reserved ${enumType.fullName} \"$it\"" }
    }

    private fun label(field: FieldDescriptor): String = when {
        field.isRepeated -> "repeated"
        field.isRequired -> "required"
        field.toProto().proto3Optional -> "optional"
        else -> "singular"
    }

    private fun type(field: FieldDescriptor): String = when (field.javaType) {
        FieldDescriptor.JavaType.MESSAGE -> field.messageType.fullName
        FieldDescriptor.JavaType.ENUM -> field.enumType.fullName
        else -> field.type.name.lowercase()
    }

    private fun oneof(field: FieldDescriptor): String =
        field.realContainingOneof?.let { " oneof ${it.name}" } ?: ""

    private fun numbers(first: Int, last: Int): String = if (first == last) "$first" else "$first to $last"

    private fun differenceMessage(changedOrRemoved: Set<String>, unlisted: Set<String>): String =
        listOf(
            "gRPC 계약 목록($LISTING_PATH)과 생성된 디스크립터가 다르다.",
            "",
            "목록에는 있는데 디스크립터에는 없는 줄. 이미 있는 계약이 바뀌었거나 없어졌다",
            indented(changedOrRemoved),
            "디스크립터에는 있는데 목록에는 없는 줄. 새로 더했거나, 바뀐 계약의 지금 모양이다",
            indented(unlisted),
            "",
            "규칙",
            "- 목록에 있는 서비스, rpc, 메시지, 필드(번호, 타입, 라벨)는 바꾸거나 지울 수 없다. " +
                "먼저 배포된 인스턴스가 그 계약으로 통신한다. proto 를 되돌린다",
            "- 새로 더한 것은 같은 변경에서 목록에도 더한다. 위의 \"목록에는 없는 줄\"을 그대로 옮긴다",
            "- 필드를 꼭 지워야 하면 proto 에서 그 필드의 번호와 이름을 reserved 로 선언하고, " +
                "목록에서 그 필드의 줄을 지운 뒤 reserved 줄을 더한다"
        ).joinToString("\n")

    private fun indented(lines: Set<String>): String =
        if (lines.isEmpty()) "  (없음)" else lines.sorted().joinToString("\n") { "  $it" }

    private companion object {
        const val LISTING_PATH = "hoppingmall-proto/src/test/resources/grpc-contract.txt"
    }
}
