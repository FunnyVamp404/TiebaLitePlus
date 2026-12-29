package com.huanchengfly.tieba.post.utils

import com.huanchengfly.tieba.post.api.models.MessageListBean
import com.huanchengfly.tieba.post.api.models.protos.Post
import com.huanchengfly.tieba.post.api.models.protos.SubPostList
import com.huanchengfly.tieba.post.api.models.protos.ThreadInfo
import com.huanchengfly.tieba.post.api.models.protos.abstractText
import com.huanchengfly.tieba.post.api.models.protos.plainText
import com.huanchengfly.tieba.post.api.models.protos.resolvedAuthorId
import com.huanchengfly.tieba.post.models.database.Block
import com.huanchengfly.tieba.post.models.database.Block.Companion.getKeywords
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.litepal.LitePal
import org.litepal.extension.delete

object BlockManager {
    private class Rules(val blocks: List<Block>) {
        private val keywordGroups = blocks.filter { it.type == Block.TYPE_KEYWORD }.mapNotNull { block ->
            runCatching {
                block.getKeywords().filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }
            }.getOrNull()
        }
        private val regexList: List<Regex> = blocks.filter { it.type == Block.TYPE_REGEX }
            .mapNotNull { block ->
                val pattern = block.keywords?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                runCatching { Regex(pattern, RegexOption.IGNORE_CASE) }.getOrNull()
            }
        private val ipLocations: Set<String> = blocks.filter { it.type == Block.TYPE_IP }
            .mapNotNull { it.keywords?.trim()?.takeIf { name -> name.isNotEmpty() } }
            .toSet()
        private val users = blocks.filter { it.type == Block.TYPE_USER }
        private val uids = users.mapNotNull { it.uid }.toSet()
        private val names = users.mapNotNull { it.username }.toSet()

        fun matchesContent(content: String): Boolean =
            keywordGroups.any { keywords -> keywords.all { content.contains(it) } } ||
                regexList.any { it.containsMatchIn(content) }

        fun matchesIp(ip: String): Boolean =
            ipLocations.any { ip.contains(it, ignoreCase = true) }

        fun matchesUser(uid: String?, name: String?): Boolean =
            (uid != null && uid in uids) || (!name.isNullOrBlank() && name in names)
    }

    private class Snapshot(val blocks: List<Block>) {
        val black = Rules(blocks.filter { it.category == Block.CATEGORY_BLACK_LIST }.toImmutableList())
        val white = Rules(blocks.filter { it.category == Block.CATEGORY_WHITE_LIST }.toImmutableList())
    }

    @Volatile
    private var snapshot = Snapshot(emptyList())

    private val version = MutableStateFlow(0)
    val rulesVersion: StateFlow<Int> = version.asStateFlow()

    private fun publish(blocks: List<Block>) {
        snapshot = Snapshot(blocks)
        version.value++
    }

    val blackList: List<Block>
        get() = snapshot.black.blocks

    val whiteList: List<Block>
        get() = snapshot.white.blocks

    @Synchronized
    private fun cacheSavedBlock(block: Block) {
        // An initialization query may already have seen an asynchronous save.
        publish(snapshot.blocks.filterNot { it.id == block.id } + block)
    }

    @Synchronized
    fun addBlock(block: Block) {
        check(block.save()) { "Failed to save block" }
        cacheSavedBlock(block)
    }

    fun addBlockAsync(
        block: Block,
        callback: ((Boolean) -> Unit)? = null,
    ) {
        block.saveAsync()
            .listen {
                if (it == true) cacheSavedBlock(block)
                callback?.invoke(it == true)
            }
    }

    @Synchronized
    fun removeBlock(id: Long) {
        LitePal.delete<Block>(id)
        publish(snapshot.blocks.filterNot { it.id == id })
    }

    @Synchronized
    fun init() {
        publish(LitePal.findAll(Block::class.java))
    }

    fun shouldBlock(content: String): Boolean {
        val rules = snapshot
        return rules.black.matchesContent(content) && !rules.white.matchesContent(content)
    }

    fun shouldBlock(userId: Long = 0L, userName: String? = null): Boolean {
        val rules = snapshot
        val uid = userId.takeIf { it != 0L }?.toString()
        return rules.black.matchesUser(uid, userName) && !rules.white.matchesUser(uid, userName)
    }

    fun shouldBlockIp(ipAddress: String?): Boolean {
        val ip = ipAddress?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val rules = snapshot
        return rules.black.matchesIp(ip) && !rules.white.matchesIp(ip)
    }

    fun ThreadInfo.shouldBlock(): Boolean =
        shouldBlock(title) || shouldBlock(abstractText) || shouldBlock(authorId, author?.name) ||
            shouldBlockIp(author?.ip_address)

    fun Post.shouldBlock(): Boolean =
        shouldBlock(content.plainText) || shouldBlock(resolvedAuthorId, author?.name) ||
            shouldBlockIp(author?.ip_address)

    fun SubPostList.shouldBlock(): Boolean =
        shouldBlock(content.plainText) || shouldBlock(resolvedAuthorId, author?.name) ||
            shouldBlockIp(author?.ip_address)

    fun MessageListBean.MessageInfoBean.shouldBlock(): Boolean =
        shouldBlock(content.orEmpty()) || shouldBlock(
            this.replyer?.id?.toLongOrNull() ?: -1,
            this.replyer?.name.orEmpty()
        )
}