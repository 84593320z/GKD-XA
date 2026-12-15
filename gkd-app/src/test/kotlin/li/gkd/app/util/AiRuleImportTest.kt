package li.gkd.app.util

import kotlinx.serialization.encodeToString
import li.gkd.app.data.AppInfo
import li.gkd.app.data.RawSubscription
import li.gkd.app.data.subscription.UsedSubsEntry
import li.gkd.app.domain.rule.RuleEnableDecision
import li.gkd.app.domain.rule.RuleEnableSource
import li.gkd.app.domain.rule.RuleGroupPolicy
import li.gkd.app.domain.rule.RuleSetting
import li.gkd.app.domain.rule.RuleSummaryBuilder
import li.gkd.app.domain.rule.RuleSwitchPolicy
import li.gkd.app.domain.rule.RuleSwitchTarget
import li.gkd.db.SubsAppGroupConfig
import li.gkd.db.SubsCategoryConfig
import li.gkd.db.SubsGroupConfig
import li.gkd.db.SubsItem
import li.gkd.db.SubscriptionConfigSnapshot
import org.junit.Assert.*
import org.junit.Test

class AiRuleImportTest {
    private val valid = """{id:'app.test',groups:[{key:0,name:'AI one',scopeKeys:[0,1],activityIds:['.Main'],excludeActivityIds:['.Blocked'],rules:[{key:10,matches:['[text="skip"]','[clickable=true]'],anyMatches:['[id="close"]'],excludeMatches:['[text="safe"]'],excludeAllMatches:['[text="a"]','[text="b"]']}]},{key:1,name:'AI two',scopeKeys:[0],rules:[{key:20,preKeys:[10],actionCdKey:10,matches:'[text="close"]'}]}]}"""

    @Test fun actualImportRetainsConditionsAndRemapsSelfAndPeerGroups() {
        val generated = AiRuleImport.parse(valid, "app.test")
        val current = RawSubscription.parse("""{id:-2,name:'Local',version:0,apps:[{id:'app.test',groups:[{key:0,name:'Existing',rules:[]}]}]}""")
        val result = AiRuleImport.merge(current, generated)
        val groups = result.apps.single().groups
        assertEquals(listOf(0,1,2), groups.map { it.key })
        assertEquals(listOf(null, false, false), groups.map { it.enable })
        assertEquals(listOf(1,2), groups[1].scopeKeys)
        assertEquals(listOf(1), groups[2].scopeKeys)
        assertEquals(listOf(10), groups[2].rules.single().preKeys)
        assertEquals(10, groups[2].rules.single().actionCdKey)
        assertEquals(listOf(".Main"), groups[1].activityIds)
        assertEquals(listOf(".Blocked"), groups[1].excludeActivityIds)
        val rule = groups[1].rules.single()
        assertEquals(2, rule.matches!!.size)
        assertEquals(1, rule.anyMatches!!.size)
        assertEquals(1, rule.excludeMatches!!.size)
        assertEquals(2, rule.excludeAllMatches!!.size)
        assertThrows(IllegalStateException::class.java) { AiRuleImport.merge(result, generated) }
    }

    @Test fun categoryAndStaleOverridesCannotEnableAiGroupsBeforeExplicitReview() {
        val appId = "app.test"
        val current = RawSubscription.parse("""{
            id:-2, name:'Local', version:0, categories:[{key:7,name:'AI',enable:true}],
            apps:[{id:'app.test',groups:[{key:0,name:'AI ordinary',enable:false,rules:[{matches:'*'}]}]}]
        }""")
        val generated = AiRuleImport.parse("""{id:'app.test',groups:[{
            key:1,name:'AI new',enable:true,requiresManualEnable:false,scopeKeys:[1],rules:[{matches:'*'}]
        }]}""", appId)
        val stale = SubsAppGroupConfig(current.id, appId, 1, enable = true)
        val saved = AiRuleImport.merge(current, generated, setOf(stale.groupKey))
        val loaded = RawSubscription.parse(json.encodeToString(saved), json5 = false)
        val (ordinary, added) = loaded.getAppGroups(appId)
        assertNull(ordinary.requiresManualEnable)
        assertEquals(2, added.key)
        assertEquals(listOf(added.key), added.scopeKeys)
        assertEquals(false, added.enable)
        assertEquals(true, added.requiresManualEnable)
        val category = loaded.categories.single()
        val enabledCategory = SubsCategoryConfig(true, loaded.id, category.key)
        val info = AppInfo(appId, "App", 10, "1.0", false, 1, false, 0)
        val item = SubsItem(loaded.id, order = 0, enable = true)
        fun summary(categoryConfig: SubsCategoryConfig?, groupConfig: SubsGroupConfig? = null) =
            RuleSummaryBuilder.build(
                subscriptions = listOf(UsedSubsEntry(item, loaded)),
                appInfoById = mapOf(appId to info),
                appConfigs = emptyList(),
                groupConfigs = listOfNotNull(stale, groupConfig),
                categoryConfigs = listOfNotNull(categoryConfig),
            )

        for (config in listOf(null, enabledCategory)) {
            val pending = summary(config)
            assertEquals(listOf(ordinary), pending.appIdToGroups.getValue(appId))
            assertEquals(1, pending.appIdToRules.getValue(appId).size)
            assertFalse(pending.appIdToAllGroups.getValue(appId).last().enable)
            assertEquals(RuleEnableDecision(false, RuleEnableSource.GroupDefault),
                RuleGroupPolicy.explainGroupEnabled(added, null, category, config))
        }
        val settings = SubscriptionConfigSnapshot(
            subsItems = listOf(item), categoryConfigs = listOf(enabledCategory), appGroupConfigs = listOf(stale),
        )
        val pendingControl = RuleGroupPolicy.controlState(loaded, added, appId, settings, info, "", emptySet())
        assertTrue(pendingControl.canEnable)
        assertFalse(pendingControl.configuredEnabled)
        assertEquals(RuleEnableSource.GroupDefault.label, pendingControl.defaultSource)
        val target = RuleSwitchTarget.AppGroup(loaded.id, appId, added.key)
        val enabled = RuleSwitchPolicy.updateGroup(target,
            SubsAppGroupConfig(loaded.id, appId, added.key), RuleSetting.Enabled)
        val reviewed = summary(enabledCategory.copy(enable = false), enabled)
        assertEquals(listOf(added), reviewed.appIdToGroups.getValue(appId))
        assertEquals(1, reviewed.appIdToRules.getValue(appId).size)
        assertEquals(RuleEnableDecision(true, RuleEnableSource.Manual),
            RuleGroupPolicy.explainGroupEnabled(added, enabled, category, enabledCategory))
        val reset = RuleSwitchPolicy.updateGroup(target, enabled, RuleSetting.FollowDefault)
        assertEquals(listOf(ordinary), summary(enabledCategory, reset).appIdToGroups.getValue(appId))
    }

    @Test fun deeplyNestedAiExtraFieldFailsWithoutDiscardingThePreviousCandidate() {
        val nested = "[".repeat(20_000) + "0" + "]".repeat(20_000)
        val source = valid.dropLast(1) + ",extra:$nested}"
        val error = assertThrows(IllegalArgumentException::class.java) { AiRuleImport.parse(source, "app.test") }
        assertEquals("AI rule data is nested too deeply", error.message)
        val candidate = AiRuleCandidate("app.test")
        val good = candidate.accept(valid)
        assertNotNull(good)
        assertNull(candidate.accept("{apps:[$source]}"))
        assertSame(good, candidate.latest)
    }

    @Test fun aiBatchNamespaceAvoidsOverflowAndNeverBindsExistingGroups() {
        val generated = AiRuleImport.parse(valid, "app.test")
        val current = RawSubscription.parse("""{id:-2,name:'Local',version:0,apps:[{id:'app.test',groups:[{key:0,name:'Existing zero',rules:[]},{key:2147483647,name:'Existing max',rules:[]},{key:-2147483648,name:'Existing min',rules:[]}]}]}""")
        val groups = AiRuleImport.merge(current, generated).apps.single().groups
        assertEquals(5, groups.map { it.key }.distinct().size)
        assertEquals(Int.MIN_VALUE + 1, groups[3].key)
        assertEquals(1, groups[4].key)
        assertEquals(listOf(groups[3].key, groups[4].key), groups[3].scopeKeys)
        assertEquals(listOf(groups[3].key), groups[4].scopeKeys)
        assertEquals(listOf(10), groups[4].rules.single().preKeys)
        assertEquals(10, groups[4].rules.single().actionCdKey)
    }

    @Test fun wrongAppEmptyInvalidDuplicateAndUnboundRulesCannotImport() {
        val invalid = listOf(
            valid.replace("app.test", "other.app"),
            """{id:'app.test',groups:[]}""",
            """{id:'app.test',groups:[{key:0,name:'Empty',rules:[]}]}""",
            """{id:'app.test',groups:[{key:0,name:'Bad',rules:[{matches:'['}]}]}""",
            """{id:'app.test',groups:[{key:0,name:'Duplicate',rules:[{key:1,matches:'*'},{key:1,matches:'*'}]}]}""",
            valid.replace("scopeKeys:[0,1]", "scopeKeys:[99]"),
            valid.replace("preKeys:[10]", "preKeys:[99]"),
            """{apps:[],globalGroups:[{key:0,name:'Global',rules:[]}]}""",
            """{apps:[{id:'app.test',groups:[]},{id:'other.app',groups:[]}]}""",
        )
        invalid.forEach { text -> assertThrows(Exception::class.java) { AiRuleImport.parse(text, "app.test") } }
    }

    @Test fun normalizedNumericRuleKeysCannotSilentlyDropRules() {
        for (key in listOf("'1'", "'01'", "1")) {
            val text = """{id:'app.test',groups:[{key:0,name:'Duplicate',rules:[{key:1,matches:'*'},{key:$key,matches:'*'}]}]}"""
            assertThrows(Exception::class.java) { AiRuleImport.parse(text, "app.test") }
        }
    }

    @Test fun failedRefinementDoesNotDiscardLatestValidatedCandidate() {
        val candidate = AiRuleCandidate("app.test")
        val good = candidate.accept(valid)
        assertNotNull(good)
        assertNull(candidate.accept("not json"))
        assertSame(good, candidate.latest)
        assertNull(candidate.accept(valid.replace("app.test", "other.app")))
        assertSame(good, candidate.latest)
    }

}
