package li.gkd.app.notif

import android.app.Application
import android.app.NotificationManager
import android.content.ContextWrapper
import android.net.Uri
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import li.gkd.app.App
import li.gkd.app.data.RawSubscription
import li.gkd.app.data.subscription.SubscriptionFileStore
import li.gkd.app.data.subscription.SubscriptionRefreshDirectorySyncShadow
import li.gkd.app.data.subscription.SubscriptionRepository
import li.gkd.app.feature.subscription.SubsAppGroupListRoute
import li.gkd.app.text.UiStrings
import li.gkd.app.util.AiRuleImport
import li.gkd.app.util.FolderUtils
import li.gkd.app.util.json
import li.gkd.app.util.saveAiRulesForReview
import li.gkd.db.Db
import li.gkd.db.LOCAL_SUBS_ID
import li.gkd.db.SubsAppGroupConfig
import li.gkd.db.SubsItem
import li.gkd.db.initialize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AiRuleReviewNotificationTest {
    private val appId = "com.example.reader"
    private val local = RawSubscription.parse(
        """{id:-2,name:'Local',version:0,apps:[{id:'com.example.reader',groups:[{key:0,name:'Existing',rules:[]}]}]}"""
    )
    private val generated = AiRuleImport.parse(
        """{id:'com.example.reader',groups:[{key:0,name:'New',enable:true,rules:[{matches:'[text="close"]'}]}]}""",
        appId,
    )

    @Test
    @Config(
        shadows = [SubscriptionRefreshDirectorySyncShadow::class],
        // Give the process-wide Room singleton a sandbox separate from other repository tests.
        instrumentedPackages = ["li.gkd.app.testisolated.ai"],
    )
    fun savesDisabledGroupBeforePostingReviewForItsAssignedKey() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        // Attach the logger's App context without starting unrelated background services.
        ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }
            .set(App(), context.baseContext)
        ReflectionHelpers.setStaticField(FolderUtils::class.java, "storageRoot", context.filesDir)
        Db.initialize(context, FolderUtils.dbFolder.resolve("ai-review-test.db").absolutePath)
        Db.subsItemDao.upsert(SubsItem(LOCAL_SUBS_ID, order = 0, enable = true))
        FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json").writeText(json.encodeToString(local))
        SubscriptionRepository.initialize()
        Db.subsAppGroupConfigDao.upsert(SubsAppGroupConfig(LOCAL_SUBS_ID, appId, 1, enable = true))

        var posts = 0
        val feedback = saveAiRulesForReview(generated) { notice ->
            posts++
            val groups = SubscriptionFileStore.load(LOCAL_SUBS_ID).getAppGroups(appId)
            assertEquals(listOf(0, 2), groups.map { it.key })
            assertEquals(false, groups.last().enable)
            assertEquals(true, groups.last().requiresManualEnable)
            assertEquals(
                SubsAppGroupListRoute(LOCAL_SUBS_ID, appId, groups.last().key),
                aiRuleReviewRoute(Uri.parse(requireNotNull(notice.uri))),
            )
            NotificationPostResult.POSTED
        }
        assertEquals(1, posts)
        assertNull(Db.subsAppGroupConfigDao.getConfig(LOCAL_SUBS_ID, appId, 1))
        assertEquals(UiStrings.ai_rule_review_saved(1), feedback)
    }

    @Test
    fun savedRulesHaveAManualReviewPathWhenNotificationIsUnavailable() = runTest {
        for (result in listOf(NotificationPostResult.PERMISSION_DENIED, NotificationPostResult.FAILED)) {
            val feedback = saveAiRulesForReview(generated, updateLocal = { transform ->
                transform(local, emptySet())
                true
            }) { result }
            assertEquals(UiStrings.ai_rule_review_notification_unavailable(1, appId), feedback)
            assertTrue(feedback.contains(appId))
        }
    }

    @Test
    fun failedWriteCannotPublishASuccessNotification() = runTest {
        val writeFailure = IllegalStateException("write failed")
        var posts = 0
        val failure = runCatching {
            saveAiRulesForReview(generated, updateLocal = { transform ->
                transform(local, emptySet())
                throw writeFailure
            }) {
                posts++
                NotificationPostResult.POSTED
            }
        }.exceptionOrNull()
        assertSame(writeFailure, failure)
        assertEquals(0, posts)
    }

    @Test
    fun notificationTargetsTheLocalAppAndFirstAddedGroupWithoutCredentials() {
        val notice = NotificationCatalog.aiRuleReview(
            appId = "com.example.reader",
            firstGroupKey = 42,
            groupCount = 3,
        )
        val nextNotice = NotificationCatalog.aiRuleReview("com.example.reader", 43, 1)
        val uri = Uri.parse(requireNotNull(notice.uri))

        assertEquals(PostedNotificationKey.AiRuleReview, notice.key)
        assertEquals(AppNotificationChannel.AiRuleReview, notice.channel)
        assertTrue(notice.notificationTag != nextNotice.notificationTag)
        assertEquals(setOf("appId", "groupKey"), uri.queryParameterNames)
        assertEquals("com.example.reader", uri.getQueryParameter("appId"))
        assertEquals("42", uri.getQueryParameter("groupKey"))
        assertEquals(
            SubsAppGroupListRoute(LOCAL_SUBS_ID, "com.example.reader", 42),
            aiRuleReviewRoute(uri),
        )
        assertFalse(uri.queryParameterNames.any { it.contains("token", ignoreCase = true) })
        assertTrue(notice.text.orEmpty().contains("com.example.reader"))
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, AppNotificationChannel.AiRuleReview.importance)
    }

    @Test
    fun reviewRouteRejectsExtraCredentialParametersAndMalformedTargets() {
        assertNull(aiRuleReviewRoute(Uri.parse(
            "gkd://rules/review?appId=com.example.reader&groupKey=42&apiKey=must-not-route"
        )))
        assertNull(aiRuleReviewRoute(Uri.parse(
            "gkd://rules/review?appId=com.example.reader&groupKey=not-an-int"
        )))
    }

    @Test
    fun unavailablePermissionSettingsAndChannelsNeverDispatch() {
        var dispatchCount = 0
        val dispatch: () -> Unit = { dispatchCount++ }

        assertEquals(
            NotificationPostResult.PERMISSION_DENIED,
            notificationPostIfAvailable(false, true, NotificationManager.IMPORTANCE_DEFAULT, dispatch),
        )
        assertEquals(
            NotificationPostResult.NOTIFICATIONS_DISABLED,
            notificationPostIfAvailable(true, false, NotificationManager.IMPORTANCE_DEFAULT, dispatch),
        )
        assertEquals(
            NotificationPostResult.CHANNEL_MISSING,
            notificationPostIfAvailable(true, true, null, dispatch),
        )
        assertEquals(
            NotificationPostResult.CHANNEL_DISABLED,
            notificationPostIfAvailable(true, true, NotificationManager.IMPORTANCE_NONE, dispatch),
        )
        assertEquals(0, dispatchCount)
    }

    @Test
    fun dispatchResultReportsSuccessAndPostingFailure() {
        var dispatchCount = 0
        val success = notificationPostIfAvailable(
            true, true, NotificationManager.IMPORTANCE_DEFAULT
        ) { dispatchCount++ }
        val failure = notificationPostIfAvailable(
            true, true, NotificationManager.IMPORTANCE_DEFAULT
        ) { throw SecurityException("notifications blocked") }

        assertEquals(NotificationPostResult.POSTED, success)
        assertEquals(NotificationPostResult.FAILED, failure)
        assertEquals(1, dispatchCount)
    }
}
