package com.hoppingmall.product.grpc

import io.grpc.BindableService
import org.junit.jupiter.api.extension.AfterAllCallback
import org.junit.jupiter.api.extension.ExtensionContext

class InventoryCommandServerPerClass : AfterAllCallback {

    private var server: InventoryCommandTestServer? = null

    fun serving(vararg services: BindableService): InventoryCommandTestServer =
        server ?: InventoryCommandTestServer(*services).also { server = it }

    override fun afterAll(context: ExtensionContext) {
        server?.close()
        server = null
    }
}
