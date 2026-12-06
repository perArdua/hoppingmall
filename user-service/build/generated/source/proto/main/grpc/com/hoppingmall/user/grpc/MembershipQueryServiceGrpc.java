package com.hoppingmall.user.grpc;

import static io.grpc.MethodDescriptor.generateFullMethodName;

/**
 */
@javax.annotation.Generated(
    value = "by gRPC proto compiler (version 1.62.2)",
    comments = "Source: membership_query.proto")
@io.grpc.stub.annotations.GrpcGenerated
public final class MembershipQueryServiceGrpc {

  private MembershipQueryServiceGrpc() {}

  public static final java.lang.String SERVICE_NAME = "hoppingmall.membership.MembershipQueryService";

  // Static method descriptors that strictly reflect the proto.
  private static volatile io.grpc.MethodDescriptor<com.hoppingmall.user.grpc.UserIdRequest,
      com.hoppingmall.user.grpc.EarningRateResponse> getGetPointEarningRateMethod;

  @io.grpc.stub.annotations.RpcMethod(
      fullMethodName = SERVICE_NAME + '/' + "GetPointEarningRate",
      requestType = com.hoppingmall.user.grpc.UserIdRequest.class,
      responseType = com.hoppingmall.user.grpc.EarningRateResponse.class,
      methodType = io.grpc.MethodDescriptor.MethodType.UNARY)
  public static io.grpc.MethodDescriptor<com.hoppingmall.user.grpc.UserIdRequest,
      com.hoppingmall.user.grpc.EarningRateResponse> getGetPointEarningRateMethod() {
    io.grpc.MethodDescriptor<com.hoppingmall.user.grpc.UserIdRequest, com.hoppingmall.user.grpc.EarningRateResponse> getGetPointEarningRateMethod;
    if ((getGetPointEarningRateMethod = MembershipQueryServiceGrpc.getGetPointEarningRateMethod) == null) {
      synchronized (MembershipQueryServiceGrpc.class) {
        if ((getGetPointEarningRateMethod = MembershipQueryServiceGrpc.getGetPointEarningRateMethod) == null) {
          MembershipQueryServiceGrpc.getGetPointEarningRateMethod = getGetPointEarningRateMethod =
              io.grpc.MethodDescriptor.<com.hoppingmall.user.grpc.UserIdRequest, com.hoppingmall.user.grpc.EarningRateResponse>newBuilder()
              .setType(io.grpc.MethodDescriptor.MethodType.UNARY)
              .setFullMethodName(generateFullMethodName(SERVICE_NAME, "GetPointEarningRate"))
              .setSampledToLocalTracing(true)
              .setRequestMarshaller(io.grpc.protobuf.ProtoUtils.marshaller(
                  com.hoppingmall.user.grpc.UserIdRequest.getDefaultInstance()))
              .setResponseMarshaller(io.grpc.protobuf.ProtoUtils.marshaller(
                  com.hoppingmall.user.grpc.EarningRateResponse.getDefaultInstance()))
              .setSchemaDescriptor(new MembershipQueryServiceMethodDescriptorSupplier("GetPointEarningRate"))
              .build();
        }
      }
    }
    return getGetPointEarningRateMethod;
  }

  /**
   * Creates a new async stub that supports all call types for the service
   */
  public static MembershipQueryServiceStub newStub(io.grpc.Channel channel) {
    io.grpc.stub.AbstractStub.StubFactory<MembershipQueryServiceStub> factory =
      new io.grpc.stub.AbstractStub.StubFactory<MembershipQueryServiceStub>() {
        @java.lang.Override
        public MembershipQueryServiceStub newStub(io.grpc.Channel channel, io.grpc.CallOptions callOptions) {
          return new MembershipQueryServiceStub(channel, callOptions);
        }
      };
    return MembershipQueryServiceStub.newStub(factory, channel);
  }

  /**
   * Creates a new blocking-style stub that supports unary and streaming output calls on the service
   */
  public static MembershipQueryServiceBlockingStub newBlockingStub(
      io.grpc.Channel channel) {
    io.grpc.stub.AbstractStub.StubFactory<MembershipQueryServiceBlockingStub> factory =
      new io.grpc.stub.AbstractStub.StubFactory<MembershipQueryServiceBlockingStub>() {
        @java.lang.Override
        public MembershipQueryServiceBlockingStub newStub(io.grpc.Channel channel, io.grpc.CallOptions callOptions) {
          return new MembershipQueryServiceBlockingStub(channel, callOptions);
        }
      };
    return MembershipQueryServiceBlockingStub.newStub(factory, channel);
  }

  /**
   * Creates a new ListenableFuture-style stub that supports unary calls on the service
   */
  public static MembershipQueryServiceFutureStub newFutureStub(
      io.grpc.Channel channel) {
    io.grpc.stub.AbstractStub.StubFactory<MembershipQueryServiceFutureStub> factory =
      new io.grpc.stub.AbstractStub.StubFactory<MembershipQueryServiceFutureStub>() {
        @java.lang.Override
        public MembershipQueryServiceFutureStub newStub(io.grpc.Channel channel, io.grpc.CallOptions callOptions) {
          return new MembershipQueryServiceFutureStub(channel, callOptions);
        }
      };
    return MembershipQueryServiceFutureStub.newStub(factory, channel);
  }

  /**
   */
  public interface AsyncService {

    /**
     */
    default void getPointEarningRate(com.hoppingmall.user.grpc.UserIdRequest request,
        io.grpc.stub.StreamObserver<com.hoppingmall.user.grpc.EarningRateResponse> responseObserver) {
      io.grpc.stub.ServerCalls.asyncUnimplementedUnaryCall(getGetPointEarningRateMethod(), responseObserver);
    }
  }

  /**
   * Base class for the server implementation of the service MembershipQueryService.
   */
  public static abstract class MembershipQueryServiceImplBase
      implements io.grpc.BindableService, AsyncService {

    @java.lang.Override public final io.grpc.ServerServiceDefinition bindService() {
      return MembershipQueryServiceGrpc.bindService(this);
    }
  }

  /**
   * A stub to allow clients to do asynchronous rpc calls to service MembershipQueryService.
   */
  public static final class MembershipQueryServiceStub
      extends io.grpc.stub.AbstractAsyncStub<MembershipQueryServiceStub> {
    private MembershipQueryServiceStub(
        io.grpc.Channel channel, io.grpc.CallOptions callOptions) {
      super(channel, callOptions);
    }

    @java.lang.Override
    protected MembershipQueryServiceStub build(
        io.grpc.Channel channel, io.grpc.CallOptions callOptions) {
      return new MembershipQueryServiceStub(channel, callOptions);
    }

    /**
     */
    public void getPointEarningRate(com.hoppingmall.user.grpc.UserIdRequest request,
        io.grpc.stub.StreamObserver<com.hoppingmall.user.grpc.EarningRateResponse> responseObserver) {
      io.grpc.stub.ClientCalls.asyncUnaryCall(
          getChannel().newCall(getGetPointEarningRateMethod(), getCallOptions()), request, responseObserver);
    }
  }

  /**
   * A stub to allow clients to do synchronous rpc calls to service MembershipQueryService.
   */
  public static final class MembershipQueryServiceBlockingStub
      extends io.grpc.stub.AbstractBlockingStub<MembershipQueryServiceBlockingStub> {
    private MembershipQueryServiceBlockingStub(
        io.grpc.Channel channel, io.grpc.CallOptions callOptions) {
      super(channel, callOptions);
    }

    @java.lang.Override
    protected MembershipQueryServiceBlockingStub build(
        io.grpc.Channel channel, io.grpc.CallOptions callOptions) {
      return new MembershipQueryServiceBlockingStub(channel, callOptions);
    }

    /**
     */
    public com.hoppingmall.user.grpc.EarningRateResponse getPointEarningRate(com.hoppingmall.user.grpc.UserIdRequest request) {
      return io.grpc.stub.ClientCalls.blockingUnaryCall(
          getChannel(), getGetPointEarningRateMethod(), getCallOptions(), request);
    }
  }

  /**
   * A stub to allow clients to do ListenableFuture-style rpc calls to service MembershipQueryService.
   */
  public static final class MembershipQueryServiceFutureStub
      extends io.grpc.stub.AbstractFutureStub<MembershipQueryServiceFutureStub> {
    private MembershipQueryServiceFutureStub(
        io.grpc.Channel channel, io.grpc.CallOptions callOptions) {
      super(channel, callOptions);
    }

    @java.lang.Override
    protected MembershipQueryServiceFutureStub build(
        io.grpc.Channel channel, io.grpc.CallOptions callOptions) {
      return new MembershipQueryServiceFutureStub(channel, callOptions);
    }

    /**
     */
    public com.google.common.util.concurrent.ListenableFuture<com.hoppingmall.user.grpc.EarningRateResponse> getPointEarningRate(
        com.hoppingmall.user.grpc.UserIdRequest request) {
      return io.grpc.stub.ClientCalls.futureUnaryCall(
          getChannel().newCall(getGetPointEarningRateMethod(), getCallOptions()), request);
    }
  }

  private static final int METHODID_GET_POINT_EARNING_RATE = 0;

  private static final class MethodHandlers<Req, Resp> implements
      io.grpc.stub.ServerCalls.UnaryMethod<Req, Resp>,
      io.grpc.stub.ServerCalls.ServerStreamingMethod<Req, Resp>,
      io.grpc.stub.ServerCalls.ClientStreamingMethod<Req, Resp>,
      io.grpc.stub.ServerCalls.BidiStreamingMethod<Req, Resp> {
    private final AsyncService serviceImpl;
    private final int methodId;

    MethodHandlers(AsyncService serviceImpl, int methodId) {
      this.serviceImpl = serviceImpl;
      this.methodId = methodId;
    }

    @java.lang.Override
    @java.lang.SuppressWarnings("unchecked")
    public void invoke(Req request, io.grpc.stub.StreamObserver<Resp> responseObserver) {
      switch (methodId) {
        case METHODID_GET_POINT_EARNING_RATE:
          serviceImpl.getPointEarningRate((com.hoppingmall.user.grpc.UserIdRequest) request,
              (io.grpc.stub.StreamObserver<com.hoppingmall.user.grpc.EarningRateResponse>) responseObserver);
          break;
        default:
          throw new AssertionError();
      }
    }

    @java.lang.Override
    @java.lang.SuppressWarnings("unchecked")
    public io.grpc.stub.StreamObserver<Req> invoke(
        io.grpc.stub.StreamObserver<Resp> responseObserver) {
      switch (methodId) {
        default:
          throw new AssertionError();
      }
    }
  }

  public static final io.grpc.ServerServiceDefinition bindService(AsyncService service) {
    return io.grpc.ServerServiceDefinition.builder(getServiceDescriptor())
        .addMethod(
          getGetPointEarningRateMethod(),
          io.grpc.stub.ServerCalls.asyncUnaryCall(
            new MethodHandlers<
              com.hoppingmall.user.grpc.UserIdRequest,
              com.hoppingmall.user.grpc.EarningRateResponse>(
                service, METHODID_GET_POINT_EARNING_RATE)))
        .build();
  }

  private static abstract class MembershipQueryServiceBaseDescriptorSupplier
      implements io.grpc.protobuf.ProtoFileDescriptorSupplier, io.grpc.protobuf.ProtoServiceDescriptorSupplier {
    MembershipQueryServiceBaseDescriptorSupplier() {}

    @java.lang.Override
    public com.google.protobuf.Descriptors.FileDescriptor getFileDescriptor() {
      return com.hoppingmall.user.grpc.MembershipQuery.getDescriptor();
    }

    @java.lang.Override
    public com.google.protobuf.Descriptors.ServiceDescriptor getServiceDescriptor() {
      return getFileDescriptor().findServiceByName("MembershipQueryService");
    }
  }

  private static final class MembershipQueryServiceFileDescriptorSupplier
      extends MembershipQueryServiceBaseDescriptorSupplier {
    MembershipQueryServiceFileDescriptorSupplier() {}
  }

  private static final class MembershipQueryServiceMethodDescriptorSupplier
      extends MembershipQueryServiceBaseDescriptorSupplier
      implements io.grpc.protobuf.ProtoMethodDescriptorSupplier {
    private final java.lang.String methodName;

    MembershipQueryServiceMethodDescriptorSupplier(java.lang.String methodName) {
      this.methodName = methodName;
    }

    @java.lang.Override
    public com.google.protobuf.Descriptors.MethodDescriptor getMethodDescriptor() {
      return getServiceDescriptor().findMethodByName(methodName);
    }
  }

  private static volatile io.grpc.ServiceDescriptor serviceDescriptor;

  public static io.grpc.ServiceDescriptor getServiceDescriptor() {
    io.grpc.ServiceDescriptor result = serviceDescriptor;
    if (result == null) {
      synchronized (MembershipQueryServiceGrpc.class) {
        result = serviceDescriptor;
        if (result == null) {
          serviceDescriptor = result = io.grpc.ServiceDescriptor.newBuilder(SERVICE_NAME)
              .setSchemaDescriptor(new MembershipQueryServiceFileDescriptorSupplier())
              .addMethod(getGetPointEarningRateMethod())
              .build();
        }
      }
    }
    return result;
  }
}
