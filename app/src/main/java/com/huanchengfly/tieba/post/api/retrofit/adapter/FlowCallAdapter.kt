package com.huanchengfly.tieba.post.api.retrofit.adapter

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import retrofit2.Call
import retrofit2.CallAdapter
import retrofit2.Callback
import retrofit2.HttpException
import retrofit2.Response
import java.lang.reflect.Type
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ResponseCallAdapter<T>(
    private val responseType: Type
) : CallAdapter<T, Flow<Response<T>>> {
    override fun adapt(call: Call<T>): Flow<Response<T>> {
        return flow {
            val clonedCall = call.clone()
            emit(
                suspendCancellableCoroutine { continuation ->
                    continuation.invokeOnCancellation { clonedCall.cancel() }
                    clonedCall.enqueue(object : Callback<T> {
                        override fun onFailure(call: Call<T>, t: Throwable) {
                            continuation.resumeWithException(t)
                        }

                        override fun onResponse(call: Call<T>, response: Response<T>) {
                            continuation.resume(response)
                        }
                    })
                }
            )
        }
    }

    override fun responseType() = responseType
}


class BodyCallAdapter<T>(private val responseType: Type) : CallAdapter<T, Flow<T>> {
    override fun adapt(call: Call<T>): Flow<T> {
        return flow {
            val clonedCall = call.clone()
            emit(
                suspendCancellableCoroutine { continuation ->
                    continuation.invokeOnCancellation { clonedCall.cancel() }
                    clonedCall.enqueue(object : Callback<T> {
                        override fun onFailure(call: Call<T>, t: Throwable) {
                            continuation.resumeWithException(t)
                        }

                        override fun onResponse(call: Call<T>, response: Response<T>) {
                            if (!response.isSuccessful) {
                                continuation.resumeWithException(HttpException(response))
                                return
                            }
                            val body = response.body()
                            if (body == null) {
                                continuation.resumeWithException(
                                    NullPointerException("Response body is null")
                                )
                                return
                            }
                            continuation.resume(body)
                        }
                    })
                }
            )
        }
    }

    override fun responseType() = responseType
}