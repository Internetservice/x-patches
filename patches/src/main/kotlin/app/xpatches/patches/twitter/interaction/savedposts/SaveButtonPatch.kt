/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.patches.twitter.interaction.savedposts

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.returnEarly
import app.morphe.patcher.util.smali.ExternalLabel
import app.morphe.util.findMutableMethodOf
import app.morphe.util.setExtensionIsPatchIncluded
import app.xpatches.patches.twitter.misc.settings.settingsPatch
import app.xpatches.patches.twitter.shared.Constants.COMPATIBILITY_X
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION_CLASS_DESCRIPTOR = "Lapp/xpatches/extension/twitter/patches/savedposts/SaveButtonPatch;"

private const val COMPOSE_RUNTIME = "Landroidx/compose/runtime/"

/** The state of the row of actions under a post: its entries and where its events go. */
internal object ActionBarStateFingerprint : Fingerprint(
    name = "toString",
    strings = listOf("InlineActionBarState(entries="),
)

/** An entry of the row: the kind of action, its count and if it is enabled. */
internal object ActionBarEntryFingerprint : Fingerprint(
    name = "toString",
    strings = listOf("InlineActionEntry(actionType="),
)

/** The event of a tap on an entry, one of the events of the row. */
internal object ActionBarClickFingerprint : Fingerprint(
    name = "toString",
    strings = listOf("DidClickInlineActionEntry(inlineActionEntry="),
)

/** A message X shows over a screen for a moment, such as that a post was bookmarked. */
internal object InAppMessageFingerprint : Fingerprint(
    name = "toString",
    strings = listOf("InAppNotification(message="),
)

/** A text that is given as it is, of the type a message takes its text as. */
internal fun literalTextFingerprint(textType: String) = Fingerprint(
    name = "toString",
    strings = listOf("Literal(text="),
    custom = { _, classDef -> classDef.superclass == textType || textType in classDef.interfaces },
)

/** An icon X has, of the type a message takes its icon as. */
internal fun staticIconFingerprint(iconType: String) = Fingerprint(
    name = "toString",
    strings = listOf("Static(icon="),
    custom = { _, classDef -> classDef.superclass == iconType || iconType in classDef.interfaces },
)

internal object MessageClassNamesFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS_DESCRIPTOR,
    name = "messageClassNames",
    returnType = "Ljava/lang/String;",
    parameters = listOf(),
)

internal object KindClassNameFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS_DESCRIPTOR,
    name = "kindClassName",
    returnType = "Ljava/lang/String;",
    parameters = listOf(),
)

/**
 * The row of actions under a post is made from a list of entries that the presenter of the
 * row hands out, and an entry is drawn by the kind of action it is. The extension adds an
 * entry of a kind X never puts into the row. The patch has that kind drawn the way the
 * bookmark button is, with the icon and the name the extension gives, and hands the events
 * of the row to the extension first, which keeps the ones about its entry.
 */
@Suppress("unused")
val saveButtonPatch = bytecodePatch(
    name = "Save button",
    description = "Adds a button left of the bookmark button that saves a copy of a post without liking or " +
            "bookmarking it. Off by default in the X Patches settings.",
) {
    compatibleWith(COMPATIBILITY_X)

    dependsOn(savePostsPatch, settingsPatch)

    execute {
        val stateType = ActionBarStateFingerprint.classDef.type
        val entryClass = ActionBarEntryFingerprint.classDef
        val entryType = entryClass.type
        val kindType = entryClass.fields.firstOrNull { !AccessFlags.STATIC.isSet(it.accessFlags) && it.type != "Ljava/lang/Long;" && it.type.startsWith("L") }?.type
            ?: throw PatchException("Could not find the kind of action of an entry")
        val eventType = ActionBarClickFingerprint.classDef.interfaces.singleOrNull()
            ?: throw PatchException("Could not find the events of the row of actions")

        fun String.className() = substring(1, length - 1).replace('/', '.')

        KindClassNameFingerprint.method.returnEarly(kindType.className())

        // What the button did is said with a message of X, like the one of a post that was bookmarked:
        // a message is made from a text and an icon. Without these the button works and says less.
        runCatching {
            val message = InAppMessageFingerprint.classDef
            val parts = message.methods.filter { it.name == "<init>" }.map { it.parameterTypes.map(CharSequence::toString) }
                .firstOrNull { it.size >= 4 && it.last() == "I" && it[it.size - 2] == "Ljava/lang/String;" }
                ?: throw PatchException("Could not find how a message is made")
            listOf(literalTextFingerprint(parts[0]).classDef.type, staticIconFingerprint(parts[1]).classDef.type, message.type)
        }.onSuccess { types ->
            MessageClassNamesFingerprint.method.returnEarly(types.joinToString("|") { it.className() })
        }

        fun Instruction.isBookmarkedKind() = opcode == Opcode.SGET_OBJECT &&
            getReference<FieldReference>().let { it?.definingClass == kindType && it.name == "RemoveFromBookmarks" }

        fun Method.instructionsOrEmpty() = implementation?.instructions ?: emptyList()

        fun Method.isComposable() = parameterTypes.any { it.startsWith(COMPOSE_RUNTIME) }

        /** If the instruction takes the number of a kind to look it up in the table of a `when`. */
        fun isKindLookup(instructions: List<Instruction>, index: Int): Boolean {
            val instruction = instructions[index]
            if (instruction.opcode != Opcode.INVOKE_VIRTUAL || instruction.getReference<MethodReference>()?.name != "ordinal") return false
            val result = instructions.getOrNull(index + 1)?.takeIf { it.opcode == Opcode.MOVE_RESULT } as? OneRegisterInstruction ?: return false
            val lookup = instructions.getOrNull(index + 2)?.takeIf { it.opcode == Opcode.AGET } as? ThreeRegisterInstruction ?: return false
            return lookup.registerC == result.registerA
        }

        // region The code that makes the row and the code that draws it.

        var presenter: ClassDef? = null
        var present: Method? = null
        // The buttons: the functions of the UI toolkit that draw an action by its kind.
        val buttons = mutableListOf<Pair<ClassDef, Method>>()
        // The rows: the functions that lay out the entries, each with a function that takes an entry.
        val rows = mutableListOf<Pair<ClassDef, Method>>()
        val entryComposables = mutableSetOf<String>()

        classDefForEach { classDef ->
            classDef.methods.forEach { method ->
                val parameters = method.parameterTypes.map(CharSequence::toString)
                if (AccessFlags.STATIC.isSet(method.accessFlags) && parameters.firstOrNull() == entryType && method.isComposable()) {
                    entryComposables += "${method.definingClass}->${method.name}(${parameters.joinToString("")})"
                }
            }
        }

        classDefForEach { classDef ->
            if (classDef.type == stateType) return@classDefForEach
            classDef.methods.forEach { method ->
                val instructions = method.instructionsOrEmpty().toList()
                if (instructions.isEmpty()) return@forEach

                // The presenter is the one that makes the state from its parts, others pass it on.
                val makesState = method.returnType == stateType && method.name != "<init>" && instructions.any {
                    (it.opcode == Opcode.INVOKE_DIRECT || it.opcode == Opcode.INVOKE_DIRECT_RANGE) &&
                        it.getReference<MethodReference>().let { reference -> reference?.definingClass == stateType && reference.name == "<init>" && reference.parameterTypes.size > 2 }
                }
                if (makesState) {
                    if (present != null) throw PatchException("More than one method makes the state of the row: ${present!!.definingClass} and ${classDef.type}")
                    presenter = classDef
                    present = method
                }

                val parameters = method.parameterTypes.map(CharSequence::toString)
                if (AccessFlags.STATIC.isSet(method.accessFlags) && parameters.firstOrNull() == kindType && method.isComposable() &&
                    instructions.any { it.isBookmarkedKind() }
                ) {
                    buttons += classDef to method
                }

                val drawsEntries = instructions.any { instruction ->
                    (instruction.opcode == Opcode.INVOKE_STATIC || instruction.opcode == Opcode.INVOKE_STATIC_RANGE) &&
                        instruction.getReference<MethodReference>()?.let { "${it.definingClass}->${it.name}(${it.parameterTypes.joinToString("")})" } in entryComposables
                }
                if (drawsEntries && instructions.indices.any { isKindLookup(instructions, it) }) rows += classDef to method
            }
        }
        val presenterClass = presenter ?: throw PatchException("Could not find the presenter of the row of actions")
        if (buttons.isEmpty()) throw PatchException("Could not find where the actions of the row are drawn")

        // endregion

        // region The presenter: where it makes the state of the row, and where it gets the events.

        mutableClassDefBy(presenterClass).findMutableMethodOf(present!!).apply {
            val instructions = implementation!!.instructions
            val stateIndex = instructions.indexOfLast {
                (it.opcode == Opcode.INVOKE_DIRECT || it.opcode == Opcode.INVOKE_DIRECT_RANGE) &&
                    it.getReference<MethodReference>().let { reference -> reference?.definingClass == stateType && reference.name == "<init>" && reference.parameterTypes.size > 2 }
            }
            if (stateIndex < 0) throw PatchException("Could not find where the state of the row is made")
            val stateCall = instructions[stateIndex]
            val entriesType = stateCall.getReference<MethodReference>()!!.parameterTypes.first().toString()
            // The entries are the first argument, after the state itself.
            val entries = when (stateCall) {
                is RegisterRangeInstruction -> stateCall.startRegister + 1
                is FiveRegisterInstruction -> stateCall.registerD
                else -> throw PatchException("Unexpected call that makes the state of the row")
            }

            fun call(what: String, matches: (MethodReference) -> Boolean) = instructions.firstNotNullOfOrNull { instruction ->
                instruction.getReference<MethodReference>()?.takeIf { (instruction.opcode == Opcode.INVOKE_STATIC || instruction.opcode == Opcode.INVOKE_INTERFACE) && matches(it) }
            }?.let { "${it.definingClass}->${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" }
                ?: throw PatchException("Could not find $what in the presenter of the row of actions")

            val toImmutableList = call("how a list of entries is made") { it.parameterTypes.map(CharSequence::toString) == listOf("Ljava/lang/Iterable;") && it.returnType == entriesType }
            val stateOf = call("how a state is made") {
                it.definingClass.startsWith(COMPOSE_RUNTIME) && it.parameterTypes.map(CharSequence::toString) == listOf("Ljava/lang/Object;") && it.returnType.startsWith(COMPOSE_RUNTIME)
            }
            val getValue = instructions.firstNotNullOfOrNull { instruction ->
                instruction.getReference<MethodReference>()?.takeIf { instruction.opcode == Opcode.INVOKE_INTERFACE && it.name == "getValue" && it.definingClass.startsWith(COMPOSE_RUNTIME) }
            } ?: throw PatchException("Could not find how a state is read in the presenter of the row of actions")

            // A state all presenters read is what has the rows made again when a post is saved.
            // The register of the entries is the only one known to be free to use here.
            addInstructionsWithLabels(
                stateIndex,
                """
                    invoke-static/range { v$entries .. v$entries }, $EXTENSION_CLASS_DESCRIPTOR->stashEntries(Ljava/lang/Object;)V
                    invoke-static { }, $EXTENSION_CLASS_DESCRIPTOR->refreshState()Ljava/lang/Object;
                    move-result-object v$entries
                    if-nez v$entries, :read
                    invoke-static { }, $EXTENSION_CLASS_DESCRIPTOR->refreshSeed()Ljava/lang/Object;
                    move-result-object v$entries
                    invoke-static/range { v$entries .. v$entries }, $stateOf
                    move-result-object v$entries
                    invoke-static/range { v$entries .. v$entries }, $EXTENSION_CLASS_DESCRIPTOR->setRefreshState(Ljava/lang/Object;)V
                    :read
                    check-cast v$entries, ${getValue.definingClass}
                    invoke-interface/range { v$entries .. v$entries }, ${getValue.definingClass}->getValue()Ljava/lang/Object;
                    invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS_DESCRIPTOR->entries(Ljava/lang/Object;)Ljava/lang/Iterable;
                    move-result-object v$entries
                    invoke-static/range { v$entries .. v$entries }, $toImmutableList
                    move-result-object v$entries
                """,
            )
        }

        val handler = presenterClass.methods.filter { method ->
            AccessFlags.STATIC.isSet(method.accessFlags) && method.parameterTypes.lastOrNull()?.toString() == eventType && method.parameterTypes.firstOrNull()?.toString() == presenterClass.type
        }.singleOrNull() ?: throw PatchException("Could not find where the presenter of the row of actions gets its events")
        mutableClassDefBy(presenterClass).findMutableMethodOf(handler).apply {
            val event = parameterTypes.dropLast(1).sumOf { if (it.toString() == "J" || it.toString() == "D") 2 else 1.toInt() }
            val leave = if (returnType == "V") "return-void" else "const/4 v0, 0x0\nreturn-object v0"
            addInstructionsWithLabels(
                0,
                """
                    invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS_DESCRIPTOR->eventPresenter(Ljava/lang/Object;)V
                    invoke-static/range { p$event .. p$event }, $EXTENSION_CLASS_DESCRIPTOR->onEvent(Ljava/lang/Object;)Z
                    move-result v0
                    if-eqz v0, :handle
                    $leave
                """,
                ExternalLabel("handle", getInstruction(0)),
            )
        }

        // endregion

        // region Drawing: the kinds of the button are drawn as the bookmark button is, with another icon and name.

        // The icon of the bookmark button is taken where the action is drawn, or in a function made there.
        val iconLambdas = buttons.flatMap { (_, method) ->
            method.instructionsOrEmpty().mapNotNull { instruction ->
                instruction.getReference<MethodReference>()?.takeIf {
                    (instruction.opcode == Opcode.INVOKE_DIRECT || instruction.opcode == Opcode.INVOKE_DIRECT_RANGE) &&
                        it.name == "<init>" && it.parameterTypes.any { type -> type.toString() == kindType }
                }?.definingClass
            }
        }.distinct().mapNotNull { type ->
            val classDef = classDefBy(type)
            classDef.methods.filter { it.name == "invoke" && it.instructionsOrEmpty().any { instruction -> instruction.isBookmarkedKind() } }
                .takeIf { it.isNotEmpty() }?.let { classDef to it }
        }

        // The icons are the constants of one type that these functions take the most different ones of.
        val iconType = (buttons.map { it.second } + iconLambdas.flatMap { it.second }).flatMap { it.instructionsOrEmpty() }
            .filter { it.opcode == Opcode.SGET_OBJECT }.mapNotNull { it.getReference<FieldReference>() }
            .filter { it.type != kindType && it.definingClass != it.type }
            .groupBy { it.type }.mapValues { (_, fields) -> fields.map { "${it.definingClass}->${it.name}" }.distinct().size }
            .maxByOrNull { it.value }?.takeIf { it.value >= 4 }?.key
            ?.takeIf { type -> classDefBy(type).methods.any { it.name == "<init>" && it.parameterTypes.map(CharSequence::toString) == listOf("I") } }
            ?: throw PatchException("Could not find the icons of the row of actions")

        var lookups = 0
        var comparisons = 0
        var icons = 0

        fun MutableMethod.mapKindLookups() {
            val instructions = implementation!!.instructions
            (instructions.size - 1 downTo 0).forEach { index ->
                if (!isKindLookup(instructions, index)) return@forEach
                val kind = (instructions[index] as FiveRegisterInstruction).registerC
                replaceInstruction(index, "invoke-static/range { v$kind .. v$kind }, $EXTENSION_CLASS_DESCRIPTOR->ordinal(Ljava/lang/Object;)I")
                lookups++
            }
        }

        fun MutableMethod.drawAsBookmarkButton() {
            val instructions = implementation!!.instructions
            (instructions.size - 1 downTo 0).forEach { index ->
                val instruction = instructions[index]
                val called = instruction.getReference<MethodReference>()
                when {
                    // The button of a bookmarked post is told by a comparison of the kind that is drawn.
                    instruction.isBookmarkedKind() -> {
                        val bookmarked = (instruction as OneRegisterInstruction).registerA
                        val comparison = instructions.getOrNull(index + 1)?.takeIf { it.opcode == Opcode.IF_EQ || it.opcode == Opcode.IF_NE } as? TwoRegisterInstruction
                        val kind = when (bookmarked) {
                            comparison?.registerA -> comparison.registerB
                            comparison?.registerB -> comparison.registerA
                            else -> throw PatchException("Unexpected use of the kind of a bookmarked post in $definingClass->$name")
                        }
                        addInstructions(
                            index + 1,
                            """
                                invoke-static { v$bookmarked, v$kind }, $EXTENSION_CLASS_DESCRIPTOR->selectedKind(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                                move-result-object v$bookmarked
                                check-cast v$bookmarked, $kindType
                            """,
                        )
                        comparisons++
                    }

                    instruction.opcode == Opcode.SGET_OBJECT && instruction.getReference<FieldReference>()?.type == iconType -> {
                        val register = (instruction as OneRegisterInstruction).registerA
                        addInstructions(
                            index + 1,
                            """
                                invoke-static/range { v$register .. v$register }, $EXTENSION_CLASS_DESCRIPTOR->icon(Ljava/lang/Object;)Ljava/lang/Object;
                                move-result-object v$register
                                check-cast v$register, $iconType
                            """,
                        )
                        icons++
                    }

                    // The name of an action is a text of the resources, read as the UI toolkit reads them.
                    instruction.opcode == Opcode.INVOKE_STATIC && called?.returnType == "Ljava/lang/String;" &&
                        called.parameterTypes.any { it.startsWith(COMPOSE_RUNTIME) } -> {
                        val result = instructions.getOrNull(index + 1)?.takeIf { it.opcode == Opcode.MOVE_RESULT_OBJECT } ?: return@forEach
                        val register = (result as OneRegisterInstruction).registerA
                        addInstructions(
                            index + 2,
                            """
                                invoke-static/range { v$register .. v$register }, $EXTENSION_CLASS_DESCRIPTOR->label(Ljava/lang/String;)Ljava/lang/String;
                                move-result-object v$register
                            """,
                        )
                    }
                }
            }
        }

        buttons.forEach { (classDef, method) ->
            mutableClassDefBy(classDef).findMutableMethodOf(method).apply {
                // The lookups first: they are found by the instructions that follow them.
                mapKindLookups()
                drawAsBookmarkButton()
            }
        }
        iconLambdas.forEach { (classDef, methods) ->
            methods.forEach { method ->
                mutableClassDefBy(classDef).findMutableMethodOf(method).apply {
                    drawAsBookmarkButton()
                    // Such a function draws the icons of other actions too, which are not the button's.
                    addInstructions(0, "invoke-static { }, $EXTENSION_CLASS_DESCRIPTOR->notDrawing()V")
                }
            }
        }
        // The row gives the bookmark button no room for a count, and so it is with the save button.
        rows.forEach { (classDef, method) -> mutableClassDefBy(classDef).findMutableMethodOf(method).mapKindLookups() }

        if (lookups == 0 || comparisons == 0 || icons < 2) {
            throw PatchException("The actions of the row are not drawn as expected: $lookups lookups, $comparisons comparisons, $icons icons")
        }

        // endregion

        setExtensionIsPatchIncluded(EXTENSION_CLASS_DESCRIPTOR)
    }
}
