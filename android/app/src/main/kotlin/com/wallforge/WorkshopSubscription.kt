package com.wallforge

import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_AreFilesInSubscriptionList_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_AreFilesInSubscriptionList_Response
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_Subscribe_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_Unsubscribe_Request
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await

// The protobuf default (0) does not select the user's Workshop subscriptions.
private const val SUBSCRIPTION_LIST = 1

internal fun subscriptionStatusRequest(ids: List<Long>) = CPublishedFile_AreFilesInSubscriptionList_Request.newBuilder()
    .setAppid(APP_ID).setListtype(SUBSCRIPTION_LIST).addAllPublishedfileids(ids).build()

internal fun subscribeRequest(id: Long) = CPublishedFile_Subscribe_Request.newBuilder()
    .setAppid(APP_ID).setListType(SUBSCRIPTION_LIST).setPublishedfileid(id).setNotifyClient(true).build()

internal fun unsubscribeRequest(id: Long) = CPublishedFile_Unsubscribe_Request.newBuilder()
    .setAppid(APP_ID).setListType(SUBSCRIPTION_LIST).setPublishedfileid(id).setNotifyClient(true).build()

internal fun CPublishedFile_AreFilesInSubscriptionList_Response.Builder.subscriptionStatus(id: Long): Boolean =
    filesList.singleOrNull { it.publishedfileid == id }?.takeIf { it.hasInlist() }?.inlist
        ?: throw UserFailure("Steam 未返回该作品的订阅状态", EResult.OK)

internal class SubscriptionUnconfirmed(desired: Boolean) : UserFailure(
    if (desired) "Steam 尚未确认订阅，请稍后刷新状态" else "Steam 尚未确认取消订阅，请稍后刷新状态",
    EResult.OK,
)

internal suspend fun confirmSubscription(desired: Boolean, read: suspend () -> Boolean): Boolean {
    // An empty OK reply only acknowledges the request. Retry reads, never the write.
    for (waitMs in longArrayOf(0, 350, 900)) {
        delay(waitMs)
        val subscribed = read()
        if (subscribed == desired) return subscribed
    }
    throw SubscriptionUnconfirmed(desired)
}

internal suspend fun SteamSession.subscription(id: Long, desired: Boolean?): Boolean {
    val service = published
    suspend fun read(): Boolean {
        val response = service.areFilesInSubscriptionList(subscriptionStatusRequest(listOf(id))).await()
        response.result.requireSuccess("无法查询订阅状态")
        return response.body.subscriptionStatus(id)
    }
    if (desired == null) return read()
    val result = if (desired) service.subscribe(subscribeRequest(id)).await().result
        else service.unsubscribe(unsubscribeRequest(id)).await().result
    result.requireSuccess(if (desired) "订阅失败" else "取消订阅失败")
    AppLog.write(Diagnostic(Event.SUBSCRIPTION_VERIFY, steamResult = result))
    return confirmSubscription(desired, ::read)
}

// One request covers a whole page of workshop items; unknown ids count as not subscribed.
internal suspend fun SteamSession.subscriptionStatuses(ids: List<Long>): Map<String, Boolean> {
    if (ids.isEmpty()) return emptyMap()
    val response = published.areFilesInSubscriptionList(subscriptionStatusRequest(ids)).await()
    response.result.requireSuccess("无法查询订阅状态")
    val files = response.body.filesList.associateBy { it.publishedfileid }
    return ids.associate { id ->
        id.toString() to (files[id]?.takeIf { it.hasInlist() }?.inlist ?: false)
    }
}
