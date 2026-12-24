package com.hoppingmall.product.inventory.service

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.InjectMocks
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.cache.Cache
import org.springframework.cache.CacheManager
import org.springframework.transaction.support.TransactionSynchronizationManager

@DisplayName("커밋 뒤 재고 캐시 삭제")
@DisplayNameGeneration(ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class InventoryCacheEvictorTest {

    @Mock
    private lateinit var cacheManagerProvider: ObjectProvider<CacheManager>

    @Mock
    private lateinit var cacheManager: CacheManager

    @Mock
    private lateinit var cache: Cache

    @Mock
    private lateinit var asyncEvictor: InventoryCacheAsyncEvictor

    @InjectMocks
    private lateinit var evictor: InventoryCacheEvictor

    @AfterEach
    fun tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization()
        }
    }

    @Test
    fun 상품_id가_비어_있으면_캐시_매니저를_찾지_않고_커밋_뒤_삭제도_등록하지_않는다() {
        TransactionSynchronizationManager.initSynchronization()

        evictor.evictInventoryCacheAfterCommit(emptyList(), asyncEvictor)

        assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty()
        verifyNoInteractions(cacheManagerProvider, cache, asyncEvictor)
    }

    @Test
    fun 캐시_매니저가_없으면_커밋_뒤_삭제를_등록하지_않는다() {
        whenever(cacheManagerProvider.getIfAvailable()).thenReturn(null)
        TransactionSynchronizationManager.initSynchronization()

        evictor.evictInventoryCacheAfterCommit(listOf(1L), asyncEvictor)

        assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty()
        verifyNoInteractions(cache, asyncEvictor)
    }

    @Test
    fun 캐시_매니저에_재고_캐시가_없으면_커밋_뒤_삭제를_등록하지_않는다() {
        whenever(cacheManagerProvider.getIfAvailable()).thenReturn(cacheManager)
        whenever(cacheManager.getCache("inventory")).thenReturn(null)
        TransactionSynchronizationManager.initSynchronization()

        evictor.evictInventoryCacheAfterCommit(listOf(1L), asyncEvictor)

        assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty()
        verifyNoInteractions(cache, asyncEvictor)
    }

    @Test
    fun 트랜잭션_동기화가_없으면_실행기를_넘겨받아도_상품마다_바로_지운다() {
        stubInventoryCache()

        evictor.evictInventoryCacheAfterCommit(listOf(1L, 2L), asyncEvictor)

        verify(cache).evict(1L)
        verify(cache).evict(2L)
        verifyNoInteractions(asyncEvictor)
    }

    @Test
    fun 트랜잭션_동기화가_있고_실행기가_없으면_커밋된_뒤에_상품마다_직접_지운다() {
        stubInventoryCache()
        TransactionSynchronizationManager.initSynchronization()

        evictor.evictInventoryCacheAfterCommit(listOf(1L, 2L))

        verify(cache, never()).evict(any())

        TransactionSynchronizationManager.getSynchronizations().forEach { it.afterCommit() }

        verify(cache).evict(1L)
        verify(cache).evict(2L)
    }

    @Test
    fun 트랜잭션_동기화가_있고_실행기를_넘겨받으면_커밋된_뒤에_실행기에_넘기고_직접_지우지_않는다() {
        stubInventoryCache()
        val productIds = listOf(1L, 2L)
        TransactionSynchronizationManager.initSynchronization()

        evictor.evictInventoryCacheAfterCommit(productIds, asyncEvictor)

        verify(asyncEvictor, never()).submit(any())

        TransactionSynchronizationManager.getSynchronizations().forEach { it.afterCommit() }

        verify(asyncEvictor).submit(productIds)
        verify(cache, never()).evict(any())
    }

    private fun stubInventoryCache() {
        whenever(cacheManagerProvider.getIfAvailable()).thenReturn(cacheManager)
        whenever(cacheManager.getCache("inventory")).thenReturn(cache)
    }
}
