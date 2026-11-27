package com.yunx.nopopup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HookTargetsTest {

    @Test
    fun primaryAndFallbackFlagsWorkAsExpected() {
        val empty = HookTargets()
        assertFalse(empty.hasPrimary)
        assertFalse(empty.hasFallbackUi)
        assertFalse(empty.isUsable)

        val primaryOnly = HookTargets(
            readStoreClass = "za.h",
            viewModelClass = "vb.k",
            stateFlowImplClass = "dd.m0",
            stateFlowGetValueMethod = "getValue",
            stateFlowUpdateStateMethod = "k",
            stateFlowSetValueMethod = "j",
        )
        assertTrue(primaryOnly.hasPrimary)
        assertFalse(primaryOnly.hasFallbackUi)
        assertTrue(primaryOnly.isUsable)

        val fallbackOnly = HookTargets(
            popupDialogClass = "kb.d",
            popupDialogMethod = "c",
            popupDialogParamTypes = listOf("za.a", "lc.a", "lc.a", "h1.m", "int"),
        )
        assertFalse(fallbackOnly.hasPrimary)
        assertTrue(fallbackOnly.hasFallbackUi)
        assertTrue(fallbackOnly.isUsable)
    }

    @Test
    fun jsonRoundTripPreservesAllFields() {
        val original = HookTargets(
            readStoreClass = "za.h",
            viewModelClass = "vb.k",
            stateFlowImplClass = "dd.m0",
            stateFlowGetValueMethod = "getValue",
            stateFlowUpdateStateMethod = "k",
            stateFlowSetValueMethod = "j",
            popupDialogClass = "kb.d",
            popupDialogMethod = "c",
            popupDialogParamTypes = listOf("za.a", "lc.a", "lc.a", "h1.m", "int"),
        )
        val restored = HookTargets.fromJson(original.toJson())
        assertEquals(original, restored)
    }
}
