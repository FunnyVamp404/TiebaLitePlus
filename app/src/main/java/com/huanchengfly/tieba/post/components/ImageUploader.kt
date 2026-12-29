package com.huanchengfly.tieba.post.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.huanchengfly.tieba.post.App
import com.huanchengfly.tieba.post.api.BOUNDARY
import com.huanchengfly.tieba.post.api.booleanToString
import com.huanchengfly.tieba.post.api.models.UploadPictureResultBean
import com.huanchengfly.tieba.post.api.retrofit.RetrofitTiebaApi
import com.huanchengfly.tieba.post.api.retrofit.body.MyMultipartBody
import com.huanchengfly.tieba.post.api.retrofit.body.buildMultipartBody
import com.huanchengfly.tieba.post.api.retrofit.exception.TiebaException
import com.huanchengfly.tieba.post.api.retrofit.exception.getErrorCode
import com.huanchengfly.tieba.post.api.retrofit.exception.getErrorMessage
import com.huanchengfly.tieba.post.utils.MD5Util
import com.huanchengfly.tieba.post.utils.appPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.withContext
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.RandomAccessFile

class ImageUploader(
    private val forumName: String,
    private val chunkSize: Int = DEFAULT_CHUNK_SIZE
) {
    companion object {
        const val DEFAULT_CHUNK_SIZE = 512000
        private const val MAX_DECODE_EDGE = 2560

        const val IMAGE_MAX_SIZE = 5242880
        const val ORIGIN_IMAGE_MAX_SIZE = 10485760

        const val PIC_WATER_TYPE_NO = "0"
        const val PIC_WATER_TYPE_USER_NAME = "1"
        const val PIC_WATER_TYPE_FORUM_NAME = "2"
    }

    fun uploadImages(
        filePaths: List<String>,
        isOriginImage: Boolean = false,
    ): Flow<List<UploadPictureResultBean>> {
        return filePaths.asFlow()
            .map { filePath ->
                uploadSinglePicture(filePath, isOriginImage)
            }
            .runningFold<UploadPictureResultBean, MutableList<UploadPictureResultBean>>(initial = mutableListOf()) { list, result ->
                list.add(result)
                list
            }
            .filter { it.size == filePaths.size }
    }

    private fun compressImage(
        filePath: String,
        bounds: BitmapFactory.Options,
        output: File,
        maxSize: Int,
    ) {
        val maxEdge = maxOf(bounds.outWidth, bounds.outHeight)
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (maxEdge > MAX_DECODE_EDGE.toLong() * inSampleSize) {
                inSampleSize *= 2
            }
        }
        val bitmap = checkNotNull(BitmapFactory.decodeFile(filePath, options)) { "图片解码失败" }
        try {
            output.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
            if (output.length() > maxSize) {
                val scale = 1080f / maxOf(bitmap.width, bitmap.height)
                if (scale < 1f) {
                    val scaled = Bitmap.createScaledBitmap(
                        bitmap,
                        (bitmap.width * scale).toInt().coerceAtLeast(1),
                        (bitmap.height * scale).toInt().coerceAtLeast(1),
                        true
                    )
                    try {
                        output.outputStream().use {
                            check(scaled.compress(Bitmap.CompressFormat.JPEG, 95, it))
                        }
                    } finally {
                        scaled.recycle()
                    }
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    suspend fun uploadSinglePicture(
        filePath: String,
        isOriginImage: Boolean = false,
    ): UploadPictureResultBean = withContext(Dispatchers.IO) {
        require(chunkSize > 0)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(filePath, bounds)
        check(bounds.outWidth > 0 && bounds.outHeight > 0) { "图片宽高不正确" }
        val maxSize = if (isOriginImage) ORIGIN_IMAGE_MAX_SIZE else IMAGE_MAX_SIZE
        val original = File(filePath)
        val tempFile = if (isOriginImage && original.length() <= maxSize) {
            null
        } else {
            File.createTempFile("upload_", ".jpg", App.INSTANCE.cacheDir)
        }
        try {
            if (tempFile != null) {
                compressImage(filePath, bounds, tempFile, maxSize)
                BitmapFactory.decodeFile(tempFile.path, bounds)
            }
            val file = tempFile ?: original
            check(file.length() in 1L..maxSize.toLong()) { "图片大小超过限制" }
            uploadChunks(file, bounds, isOriginImage)
        } finally {
            tempFile?.delete()
        }
    }

    private suspend fun uploadChunks(
        file: File,
        bounds: BitmapFactory.Options,
        isOriginImage: Boolean,
    ): UploadPictureResultBean {
        val fileLength = file.length()
        val fileMd5 = MD5Util.toMd5(file)
        val picWatermarkType =
            App.INSTANCE.appPreferences.picWatermarkType ?: PIC_WATER_TYPE_FORUM_NAME
        var result: UploadPictureResultBean? = null
        RandomAccessFile(file, "r").use { input ->
            var offset = 0L
            while (offset < fileLength) {
                currentCoroutineContext().ensureActive()
                val chunk = offset / chunkSize
                val length = minOf(chunkSize.toLong(), fileLength - offset).toInt()
                val isFinish = offset + length == fileLength
                val chunkBytes = ByteArray(length)
                input.readFully(chunkBytes)
                val body = buildMultipartBody(BOUNDARY) {
                    setType(MyMultipartBody.FORM)
                    addFormDataPart("alt", "json")
                    addFormDataPart("chunkNo", "${chunk + 1}")
                    if (forumName.isNotEmpty()) addFormDataPart("forum_name", forumName)
                    addFormDataPart("groupId", "1")
                    addFormDataPart("height", "${bounds.outHeight}")
                    addFormDataPart("isFinish", isFinish.booleanToString())
                    addFormDataPart("is_bjh", "0")
                    addFormDataPart("pic_water_type", picWatermarkType)
                    addFormDataPart("resourceId", "$fileMd5$chunkSize")
                    addFormDataPart("saveOrigin", isOriginImage.booleanToString())
                    addFormDataPart("size", "$fileLength")
                    if (forumName.isNotEmpty()) addFormDataPart("small_flow_fname", forumName)
                    addFormDataPart("width", "${bounds.outWidth}")
                    addFormDataPart("chunk", "file", chunkBytes.toRequestBody())
                }
                result = RetrofitTiebaApi.OFFICIAL_TIEBA_API.uploadPicture(body)
                    .catch {
                        throw UploadPictureFailedException(it.getErrorCode(), it.getErrorMessage())
                    }
                    .last()
                offset += length
            }
        }
        val uploaded = result ?: throw UploadPictureFailedException()
        if (uploaded.picId.isNullOrEmpty() || uploaded.picInfo == null) {
            throw UploadPictureFailedException()
        }
        return uploaded
    }
}

class UploadPictureFailedException(
    override val code: Int = -1,
    override val message: String = "上传图片失败",
) : TiebaException(message)