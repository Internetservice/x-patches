/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.patches.twitter.misc.settings

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.Match
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.resource.ResourceType
import app.morphe.patcher.resourceLiteral
import app.morphe.patcher.util.getReference
import app.morphe.util.indexOfFirstInstructionOrThrow
import app.morphe.util.indexOfFirstInstructionReversedOrThrow
import app.xpatches.patches.twitter.misc.extension.sharedExtensionPatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val ACTION_CLASS_DESCRIPTOR = "Lapp/xpatches/extension/twitter/settings/OpenSettingsAction;"
private const val ENTRY_TITLE = "X Patches"
private const val STRING = "Ljava/lang/String;"
private const val FUNCTION0 = "Lkotlin/jvm/functions/Function0;"

/**
 * The navigation drawer content up to 12.37. Its bottom section emits "Settings and privacy" and
 * "Help Center" through the drawer item composable.
 */
internal object DrawerContentFingerprint : Fingerprint(
    filters = listOf(
        resourceLiteral(ResourceType.STRING, "drawer_settings_title"),
        resourceLiteral(ResourceType.STRING, "help_center"),
    ),
)

/**
 * The title of a navigation drawer item. Since 12.50 the drawer walks lists of item objects
 * and resolves the title and the icon of each with a mapper.
 */
internal object DrawerItemTitleFingerprint : Fingerprint(
    returnType = STRING,
    filters = listOf(
        resourceLiteral(ResourceType.STRING, "help_center"),
        resourceLiteral(ResourceType.STRING, "drawer_settings_title"),
    ),
)

/**
 * The navigation drawer of 12.50 and newer.
 *
 * @param content The lambda emitting the entries of the item lists.
 * @param titleMapper The method resolving the title of an item.
 * @param titleIndex The index in [content] of the [titleMapper] call for a plain entry,
 *   such as "Settings and privacy" or "Help Center".
 * @param entryIndex The index in [content] of the composable call emitting that entry.
 */
internal class ItemListDrawer(
    val content: Match,
    val titleMapper: Method,
    val titleIndex: Int,
    val entryIndex: Int,
) {
    /**
     * The indices of all [titleMapper] calls in [content], one per kind of entry.
     */
    val titleIndices: List<Int>
        get() = content.originalMethod.implementation!!.instructions
            .withIndex()
            .filter { it.value.getReference<MethodReference>()?.isSameMethod(titleMapper) == true }
            .map { it.index }
}

internal fun MethodReference.isSameMethod(other: MethodReference) =
    name == other.name &&
        definingClass == other.definingClass &&
        returnType == other.returnType &&
        parameterTypes.map { it.toString() } == other.parameterTypes.map { it.toString() }

/**
 * @return If the method is a composable emitting a drawer entry with the title it is given.
 */
internal fun MethodReference.isDrawerEntryComposable() = returnType == "V" &&
    parameterTypes.count { it.toString() == STRING } == 1 &&
    parameterTypes.any { it.endsWith("/Composer;") }

private val Instruction.firstArgumentRegister
    get() = when (this) {
        is RegisterRangeInstruction -> startRegister
        is FiveRegisterInstruction -> registerC
        else -> null
    }

private fun Instruction.isStaticCall() = opcode == Opcode.INVOKE_STATIC || opcode == Opcode.INVOKE_STATIC_RANGE

/**
 * Finds the drawer of 12.50 and newer.
 *
 * The lambda emitting the entries is the caller of the title mapper that resolves the icon of the
 * same item right after and passes both to an entry composable taking the icon first:
 *
 * ```
 * invoke-static { item, compact, composer }, titleMapper
 * move-result-object title
 * invoke-static { item }, iconMapper
 * move-result-object icon
 * ...
 * invoke-static/range { icon, style, onClick, title, modifier, composer, changed }, entry
 * ```
 *
 * @return The drawer, or null if the app has the drawer of 12.37 and older.
 */
internal fun BytecodePatchContext.itemListDrawerOrNull(): ItemListDrawer? {
    val titleMapper = DrawerItemTitleFingerprint.originalMethodOrNull ?: return null
    val itemType = titleMapper.parameterTypes.firstOrNull()?.toString()
        ?: throw PatchException("Unexpected drawer item title mapper: $titleMapper")

    val drawers = Fingerprint(filters = listOf(methodCall(titleMapper))).matchAllOrNull().orEmpty().mapNotNull { match ->
        val instructions = match.originalMethod.implementation?.instructions?.toList() ?: return@mapNotNull null

        instructions.indices.firstNotNullOfOrNull { titleIndex ->
            val titleCall = instructions[titleIndex]
            if (!titleCall.isStaticCall() || titleCall.getReference<MethodReference>()?.isSameMethod(titleMapper) != true) {
                return@firstNotNullOfOrNull null
            }
            val title = instructions.getOrNull(titleIndex + 1)?.takeIf { it.opcode == Opcode.MOVE_RESULT_OBJECT }
                ?: return@firstNotNullOfOrNull null

            val iconCall = instructions.getOrNull(titleIndex + 2)?.takeIf { it.isStaticCall() }
                ?: return@firstNotNullOfOrNull null
            val iconMapper = iconCall.getReference<MethodReference>()
                ?.takeIf { it.parameterTypes.map(CharSequence::toString) == listOf(itemType) }
                ?: return@firstNotNullOfOrNull null
            if (iconCall.firstArgumentRegister != titleCall.firstArgumentRegister) return@firstNotNullOfOrNull null
            val icon = instructions.getOrNull(titleIndex + 3)?.takeIf { it.opcode == Opcode.MOVE_RESULT_OBJECT }
                ?: return@firstNotNullOfOrNull null

            // The entry call follows before the title of another kind of entry is resolved.
            for (entryIndex in titleIndex + 4..instructions.lastIndex) {
                val entryCall = instructions[entryIndex]
                val entry = entryCall.getReference<MethodReference>() ?: continue
                if (entry.isSameMethod(titleMapper)) break
                if (entryCall.opcode != Opcode.INVOKE_STATIC_RANGE || !entry.isDrawerEntryComposable()) continue

                val start = (entryCall as RegisterRangeInstruction).startRegister
                val parameters = entry.parameterTypes.map { it.toString() }
                if (parameters.first() == iconMapper.returnType &&
                    FUNCTION0 in parameters &&
                    entryCall.registerCount == parameters.size &&
                    (icon as OneRegisterInstruction).registerA == start &&
                    (title as OneRegisterInstruction).registerA == start + parameters.indexOf(STRING)
                ) {
                    return@firstNotNullOfOrNull ItemListDrawer(match, titleMapper, titleIndex, entryIndex)
                }
            }
            null
        }
    }

    return drawers.singleOrNull()
        ?: throw PatchException("Found ${drawers.size} drawers emitting plain entries, expected one")
}

/**
 * Adds an "X Patches" entry after "Help Center" in the navigation drawer, built with the same
 * composable as the entries around it.
 */
internal val drawerEntryPatch = bytecodePatch(
    default = false,
) {
    dependsOn(sharedExtensionPatch)

    execute {
        if (DrawerContentFingerprint.matchOrNull() != null) {
            addEntryToDrawerContent()
        } else {
            addEntryToItemList(itemListDrawerOrNull() ?: throw DrawerContentFingerprint.patchException())
        }
    }
}

/**
 * 12.30 to 12.37: the drawer content calls the item composable for every entry in turn.
 */
private fun BytecodePatchContext.addEntryToDrawerContent() {
    DrawerContentFingerprint.let {
        it.method.apply {
            val settingsTitleIndex = it.instructionMatches[0].index
            val helpCenterTitleIndex = it.instructionMatches[1].index

            // The drawer item composable call of the Help Center entry:
            // invoke-static/range { title, icon, onClick, modifier, trailing, composer, changed, defaults }
            val itemCallIndex = indexOfFirstInstructionOrThrow(helpCenterTitleIndex, Opcode.INVOKE_STATIC_RANGE)
            val itemCall = getInstruction<RegisterRangeInstruction>(itemCallIndex)
            val itemComposable = itemCall.getReference<MethodReference>()
                ?: throw PatchException("Could not find the drawer item composable")
            if (itemCall.registerCount != 8) {
                throw PatchException("Unexpected drawer item composable: $itemComposable")
            }
            val r = itemCall.startRegister

            // The composer is restored from the call registers right after the call.
            val restore = getInstruction<TwoRegisterInstruction>(itemCallIndex + 1)
            if (restore.opcode != Opcode.MOVE_OBJECT || restore.registerB != r + 5) {
                throw PatchException("Unexpected instruction after the drawer item call: $restore")
            }
            val composerRegister = restore.registerA

            // The defaults mask the surrounding entries pass.
            val defaultsIndex = indexOfFirstInstructionReversedOrThrow(itemCallIndex) {
                this is WideLiteralInstruction && (this as OneRegisterInstruction).registerA == r + 7
            }
            val defaults = getInstruction<WideLiteralInstruction>(defaultsIndex).wideLiteral

            // The icon of the Settings and privacy entry.
            val iconIndex = indexOfFirstInstructionOrThrow(settingsTitleIndex, Opcode.SGET_OBJECT)
            val icon = getInstruction(iconIndex).getReference<FieldReference>()
                ?: throw PatchException("Could not find the settings icon")

            val parameters = itemComposable.parameterTypes.joinToString("")
            addInstructions(
                itemCallIndex + 2,
                """
                    const-string v$r, "$ENTRY_TITLE"
                    sget-object v${r + 1}, ${icon.definingClass}->${icon.name}:${icon.type}
                    new-instance v${r + 2}, $ACTION_CLASS_DESCRIPTOR
                    invoke-direct { v${r + 2} }, $ACTION_CLASS_DESCRIPTOR-><init>()V
                    const/16 v${r + 3}, 0x0
                    const/16 v${r + 4}, 0x0
                    move-object/from16 v${r + 5}, v$composerRegister
                    const/16 v${r + 6}, 0x0
                    const/16 v${r + 7}, $defaults
                    invoke-static/range { v$r .. v${r + 7} }, ${itemComposable.definingClass}->${itemComposable.name}($parameters)${itemComposable.returnType}
                    move-object/from16 v$composerRegister, v${r + 5}
                """,
            )
        }
    }
}

/**
 * 12.50 and newer: the drawer walks its item lists. The plain entry composable is called a second
 * time right after it emitted the Help Center item, with the icon of the Settings and privacy item.
 */
private fun BytecodePatchContext.addEntryToItemList(drawer: ItemListDrawer) {
    // The item objects are compared right before their title is resolved.
    fun itemOf(literalIndex: Int): FieldReference {
        val index = drawer.titleMapper.indexOfFirstInstructionReversedOrThrow(literalIndex, Opcode.SGET_OBJECT)
        return drawer.titleMapper.implementation!!.instructions.elementAt(index).getReference<FieldReference>()
            ?.takeIf { it.type == it.definingClass }
            ?: throw PatchException("Could not find the drawer item of the title at $literalIndex")
    }

    val titleMatches = DrawerItemTitleFingerprint.instructionMatches
    val helpCenterItem = itemOf(titleMatches[0].index)
    val settingsItem = itemOf(titleMatches[1].index)

    drawer.content.method.apply {
        val itemRegister = getInstruction(drawer.titleIndex).firstArgumentRegister
            ?: throw PatchException("Unexpected drawer item title call")
        val iconMapper = getInstruction(drawer.titleIndex + 2).getReference<MethodReference>()!!

        val entryCall = getInstruction<RegisterRangeInstruction>(drawer.entryIndex)
        val entry = entryCall.getReference<MethodReference>()!!
        val parameters = entry.parameterTypes.map { it.toString() }
        val start = entryCall.startRegister
        val iconRegister = start
        val onClickRegister = start + parameters.indexOf(FUNCTION0)
        val titleRegister = start + parameters.indexOf(STRING)

        // The item has to be the one the title was resolved for when the entry is emitted.
        (drawer.titleIndex + 1 until drawer.entryIndex).forEach { index ->
            val instruction = getInstruction(index)
            if (instruction.opcode.setsRegister() && (instruction as? OneRegisterInstruction)?.registerA == itemRegister) {
                throw PatchException("The drawer item is overwritten before its entry is emitted: $instruction")
            }
        }

        // The call left its arguments in place, so the style, modifier and composer are reused,
        // while the icon, action and title are per entry and dead after the call.
        addInstructionsWithLabels(
            drawer.entryIndex + 1,
            """
                sget-object v$iconRegister, ${helpCenterItem.definingClass}->${helpCenterItem.name}:${helpCenterItem.type}
                if-ne v$itemRegister, v$iconRegister, :other_item
                sget-object v$iconRegister, ${settingsItem.definingClass}->${settingsItem.name}:${settingsItem.type}
                invoke-static/range { v$iconRegister .. v$iconRegister }, ${iconMapper.definingClass}->${iconMapper.name}(${iconMapper.parameterTypes.joinToString("")})${iconMapper.returnType}
                move-result-object v$iconRegister
                if-eqz v$iconRegister, :other_item
                new-instance v$onClickRegister, $ACTION_CLASS_DESCRIPTOR
                invoke-direct/range { v$onClickRegister .. v$onClickRegister }, $ACTION_CLASS_DESCRIPTOR-><init>()V
                const-string v$titleRegister, "$ENTRY_TITLE"
                invoke-static/range { v$start .. v${start + parameters.size - 1} }, ${entry.definingClass}->${entry.name}(${parameters.joinToString("")})${entry.returnType}
                :other_item
                nop
            """,
        )
    }
}
