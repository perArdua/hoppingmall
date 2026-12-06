package com.hoppingmall.user.grpc

import com.hoppingmall.user.grpc.MembershipQueryServiceGrpc.getServiceDescriptor
import io.grpc.CallOptions
import io.grpc.CallOptions.DEFAULT
import io.grpc.Channel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.ServerServiceDefinition
import io.grpc.ServerServiceDefinition.builder
import io.grpc.ServiceDescriptor
import io.grpc.Status.UNIMPLEMENTED
import io.grpc.StatusException
import io.grpc.kotlin.AbstractCoroutineServerImpl
import io.grpc.kotlin.AbstractCoroutineStub
import io.grpc.kotlin.ClientCalls.unaryRpc
import io.grpc.kotlin.ServerCalls.unaryServerMethodDefinition
import io.grpc.kotlin.StubFor
import kotlin.String
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * Holder for Kotlin coroutine-based client and server APIs for
 * hoppingmall.membership.MembershipQueryService.
 */
public object MembershipQueryServiceGrpcKt {
  public const val SERVICE_NAME: String = MembershipQueryServiceGrpc.SERVICE_NAME

  @JvmStatic
  public val serviceDescriptor: ServiceDescriptor
    get() = getServiceDescriptor()

  public val getPointEarningRateMethod: MethodDescriptor<UserIdRequest, EarningRateResponse>
    @JvmStatic
    get() = MembershipQueryServiceGrpc.getGetPointEarningRateMethod()

  /**
   * A stub for issuing RPCs to a(n) hoppingmall.membership.MembershipQueryService service as
   * suspending coroutines.
   */
  @StubFor(MembershipQueryServiceGrpc::class)
  public class MembershipQueryServiceCoroutineStub @JvmOverloads constructor(
    channel: Channel,
    callOptions: CallOptions = DEFAULT,
  ) : AbstractCoroutineStub<MembershipQueryServiceCoroutineStub>(channel, callOptions) {
    override fun build(channel: Channel, callOptions: CallOptions):
        MembershipQueryServiceCoroutineStub = MembershipQueryServiceCoroutineStub(channel,
        callOptions)

    /**
     * Executes this RPC and returns the response message, suspending until the RPC completes
     * with [`Status.OK`][io.grpc.Status].  If the RPC completes with another status, a
     * corresponding
     * [StatusException] is thrown.  If this coroutine is cancelled, the RPC is also cancelled
     * with the corresponding exception as a cause.
     *
     * @param request The request message to send to the server.
     *
     * @param headers Metadata to attach to the request.  Most users will not need this.
     *
     * @return The single response from the server.
     */
    public suspend fun getPointEarningRate(request: UserIdRequest, headers: Metadata = Metadata()):
        EarningRateResponse = unaryRpc(
      channel,
      MembershipQueryServiceGrpc.getGetPointEarningRateMethod(),
      request,
      callOptions,
      headers
    )
  }

  /**
   * Skeletal implementation of the hoppingmall.membership.MembershipQueryService service based on
   * Kotlin coroutines.
   */
  public abstract class MembershipQueryServiceCoroutineImplBase(
    coroutineContext: CoroutineContext = EmptyCoroutineContext,
  ) : AbstractCoroutineServerImpl(coroutineContext) {
    /**
     * Returns the response to an RPC for
     * hoppingmall.membership.MembershipQueryService.GetPointEarningRate.
     *
     * If this method fails with a [StatusException], the RPC will fail with the corresponding
     * [io.grpc.Status].  If this method fails with a [java.util.concurrent.CancellationException],
     * the RPC will fail
     * with status `Status.CANCELLED`.  If this method fails for any other reason, the RPC will
     * fail with `Status.UNKNOWN` with the exception as a cause.
     *
     * @param request The request from the client.
     */
    public open suspend fun getPointEarningRate(request: UserIdRequest): EarningRateResponse = throw
        StatusException(UNIMPLEMENTED.withDescription("Method hoppingmall.membership.MembershipQueryService.GetPointEarningRate is unimplemented"))

    final override fun bindService(): ServerServiceDefinition = builder(getServiceDescriptor())
      .addMethod(unaryServerMethodDefinition(
      context = this.context,
      descriptor = MembershipQueryServiceGrpc.getGetPointEarningRateMethod(),
      implementation = ::getPointEarningRate
    )).build()
  }
}
