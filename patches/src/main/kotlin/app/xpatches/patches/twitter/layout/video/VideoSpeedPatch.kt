/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.patches.twitter.layout.video

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.util.findMutableMethodOf
import app.morphe.patcher.util.getReference
import app.morphe.util.indexOfFirstInstructionOrThrow
import app.morphe.util.indexOfFirstInstructionReversedOrThrow
import app.morphe.util.indexOfFirstStringInstructionOrThrow
import app.morphe.patcher.util.returnEarly
import app.morphe.util.setExtensionIsPatchIncluded
import app.xpatches.patches.twitter.misc.settings.settingsPatch
import app.xpatches.patches.twitter.shared.Constants.COMPATIBILITY_X
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION_CLASS_DESCRIPTOR = "Lapp/xpatches/extension/twitter/patches/video/VideoSpeedPatch;"

@Suppress("unused")
val videoSpeedPatch = bytecodePatch(
    name = "Video speed",
    description = "Remembers the playback speed for every video, lets you set your own speed levels, " +
            "such as 0.25, 0.5, 0.75, 1, 1.5, 2, 2.5 and 3, and changes the speed while a video is held: " +
            "the right half speeds up, the left half slows down, both adjustable.",
) {
    compatibleWith(COMPATIBILITY_X)

    dependsOn(settingsPatch)

    execute {
        setExtensionIsPatchIncluded(EXTENSION_CLASS_DESCRIPTOR)

        val enumType = PlaybackSpeedEnumFingerprint.originalClassDef.type

        // region Remember the speed: the stored "locked speed" flag is forced on.

        PersistentVideoSettingsLoadFingerprint.method.apply {
            val keyIndex = indexOfFirstStringInstructionOrThrow(LOCKED_SPEED_KEY)
            val resultIndex = indexOfFirstInstructionOrThrow(keyIndex, Opcode.MOVE_RESULT)
            val register = getInstruction<OneRegisterInstruction>(resultIndex).registerA
            addInstructions(
                resultIndex + 1,
                """
                    invoke-static/range { v$register .. v$register }, $EXTENSION_CLASS_DESCRIPTOR->isSpeedLocked(Z)Z
                    move-result v$register
                """,
            )

            // A feature variant resets the stored speed to 1x on launch. The decision is a flag
            // checked right after the key of the stored speed is loaded. The check itself is
            // hooked, as the instruction the flag is settled at is a branch target of the other
            // variants, which an insertion before it would be skipped by.
            val speedKeyIndex = indexOfFirstStringInstructionOrThrow(SPEED_KEY)
            val resetCheckIndex = indexOfFirstInstructionOrThrow(speedKeyIndex, Opcode.IF_EQZ)
            val resetRegister = getInstruction<OneRegisterInstruction>(resetCheckIndex).registerA

            // The stored level, as resolved from its name, is logged to diagnose resets.
            val loadIndex = indexOfFirstInstructionOrThrow(speedKeyIndex) {
                (opcode == Opcode.INVOKE_STATIC || opcode == Opcode.INVOKE_STATIC_RANGE) &&
                        getReference<MethodReference>()?.returnType == enumType
            }
            val loadedIndex = loadIndex + 1
            val loadedInstruction = getInstruction<OneRegisterInstruction>(loadedIndex)
            if (loadedInstruction.opcode != Opcode.MOVE_RESULT_OBJECT) {
                throw PatchException("Unexpected instruction after resolving the stored speed: $loadedInstruction")
            }
            val loadedRegister = loadedInstruction.registerA
            addInstructions(
                loadedIndex + 1,
                "invoke-static/range { v$loadedRegister .. v$loadedRegister }, $EXTENSION_CLASS_DESCRIPTOR->onSpeedLoaded(Ljava/lang/Object;)V",
            )

            addInstructions(
                resetCheckIndex,
                """
                    invoke-static/range { v$resetRegister .. v$resetRegister }, $EXTENSION_CLASS_DESCRIPTOR->shouldResetSpeed(Z)Z
                    move-result v$resetRegister
                """,
            )
        }

        // Every save of the speed is logged as well. The setter takes the level and is part of
        // the loader class up to 12.37, of the settings controller since 12.50.
        playbackSpeedSaveFingerprint(enumType).method.apply {
            val levelRegister = if (AccessFlags.STATIC.isSet(accessFlags)) "p0" else "p1"
            addInstructions(
                0,
                "invoke-static/range { $levelRegister .. $levelRegister }, $EXTENSION_CLASS_DESCRIPTOR->onSpeedSaved(Ljava/lang/Object;)V",
            )
        }

        // endregion

        // region Speed levels: the enum values are rebuilt from the settings.

        val enumClass = PlaybackSpeedEnumFingerprint.classDef
        val clinit = PlaybackSpeedEnumFingerprint.method

        // The extension initializes the enum itself when a level is needed before X did.
        EnumClassNameFingerprint.method.returnEarly(enumType.substring(1, enumType.length - 1).replace('/', '.'))

        val valuesField = enumClass.fields.firstOrNull { it.type == "[$enumType" && AccessFlags.STATIC.isSet(it.accessFlags) }
            ?: throw PatchException("Could not find the values array of the speed enum")
        val entriesField = enumClass.fields.firstOrNull { it.type == "Lkotlin/enums/EnumEntries;" }
            ?: throw PatchException("Could not find the entries of the speed enum")
        val constructor = enumClass.methods.firstOrNull { it.name == "<init>" && it.parameterTypes == listOf("Ljava/lang/String;", "I", "F") }
            ?: throw PatchException("Could not find the constructor of the speed enum")

        val entriesIndex = clinit.indexOfFirstInstructionOrThrow { getReference<FieldReference>()?.name == entriesField.name }
        val entriesFactory = clinit.getInstruction(clinit.indexOfFirstInstructionReversedOrThrow(entriesIndex, Opcode.INVOKE_STATIC))
            .getReference<MethodReference>() ?: throw PatchException("Could not find the entries factory of the speed enum")
        val entriesFactoryDescriptor = "${entriesFactory.definingClass}->${entriesFactory.name}(${entriesFactory.parameterTypes.joinToString("")})${entriesFactory.returnType}"

        // Only four registers are available, so the array is held by the extension while it is filled.
        val returnIndex = clinit.indexOfFirstInstructionOrThrow(entriesIndex, Opcode.RETURN_VOID)
        clinit.addInstructionsWithLabels(
            returnIndex,
            """
                sget-object v0, $enumType->${valuesField.name}:[$enumType
                invoke-static { v0 }, $EXTENSION_CLASS_DESCRIPTOR->customSpeedCount([Ljava/lang/Object;)I
                move-result v1
                if-eqz v1, :keep
                new-array v0, v1, [$enumType
                invoke-static { v0 }, $EXTENSION_CLASS_DESCRIPTOR->setSpeeds([Ljava/lang/Object;)V
                const/4 v2, 0x0
                :next
                if-ge v2, v1, :built
                new-instance v0, $enumType
                invoke-static { v2 }, $EXTENSION_CLASS_DESCRIPTOR->customSpeedName(I)Ljava/lang/String;
                move-result-object v1
                invoke-static { v2 }, $EXTENSION_CLASS_DESCRIPTOR->customSpeedValue(I)F
                move-result v3
                invoke-direct { v0, v1, v2, v3 }, $enumType-><init>(Ljava/lang/String;IF)V
                invoke-static { }, $EXTENSION_CLASS_DESCRIPTOR->speeds()[Ljava/lang/Object;
                move-result-object v1
                aput-object v0, v1, v2
                add-int/lit8 v2, v2, 0x1
                invoke-static { }, $EXTENSION_CLASS_DESCRIPTOR->customSpeedCount()I
                move-result v1
                goto :next
                :built
                invoke-static { }, $EXTENSION_CLASS_DESCRIPTOR->speeds()[Ljava/lang/Object;
                move-result-object v0
                check-cast v0, [$enumType
                sput-object v0, $enumType->${valuesField.name}:[$enumType
                invoke-static { v0 }, $entriesFactoryDescriptor
                move-result-object v0
                sput-object v0, $enumType->${entriesField.name}:Lkotlin/enums/EnumEntries;
                :keep
                nop
            """,
        )

        // Names stored before the levels changed are mapped to a current level.
        enumClass.methods.firstOrNull { it.name == "valueOf" }?.addInstructions(
            0,
            """
                invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS_DESCRIPTOR->speedName(Ljava/lang/String;)Ljava/lang/String;
                move-result-object p0
            """,
        ) ?: throw PatchException("Could not find valueOf of the speed enum")

        // region Hold to change the speed: the level X plays at while a video is held is a static
        // field of a holder class, every read of it is routed through the extension.

        val holdSpeedField = run {
            var found: FieldReference? = null
            classDefForEach { classDef ->
                if (found != null || classDef.type == enumType) return@classDefForEach
                val field = classDef.fields.singleOrNull { it.type == enumType && AccessFlags.STATIC.isSet(it.accessFlags) }
                    ?: return@classDefForEach
                if (classDef.fields.count() != 1) return@classDefForEach
                val initializesWithX2 = classDef.methods.firstOrNull { it.name == "<clinit>" }?.implementation?.instructions?.any {
                    it.opcode == Opcode.SGET_OBJECT && it.getReference<FieldReference>().let { ref ->
                        ref?.definingClass == enumType && ref.name == "X2"
                    }
                } == true
                if (initializesWithX2) found = field
            }
            found ?: throw PatchException("Could not find the hold speed holder")
        }

        classDefForEach { classDef ->
            classDef.methods.forEach { method ->
                if (classDef.type == holdSpeedField.definingClass && method.name == "<clinit>") return@forEach
                val instructions = method.implementation?.instructions ?: return@forEach
                val readsHoldSpeed = instructions.any { instruction ->
                    instruction.opcode == Opcode.SGET_OBJECT && instruction.getReference<FieldReference>().let {
                        it?.definingClass == holdSpeedField.definingClass && it.name == holdSpeedField.name
                    }
                }
                if (!readsHoldSpeed) return@forEach

                mutableClassDefBy(classDef).findMutableMethodOf(method).apply {
                    val mutableInstructions = implementation!!.instructions
                    (mutableInstructions.size - 1 downTo 0).forEach { index ->
                        val instruction = mutableInstructions[index]
                        val field = instruction.getReference<FieldReference>()
                        if (instruction.opcode != Opcode.SGET_OBJECT || field?.definingClass != holdSpeedField.definingClass || field.name != holdSpeedField.name) return@forEach
                        val register = (instruction as OneRegisterInstruction).registerA
                        replaceInstruction(index, "invoke-static { }, $EXTENSION_CLASS_DESCRIPTOR->holdSpeed()Ljava/lang/Object;")
                        addInstructions(
                            index + 1,
                            """
                                move-result-object v$register
                                check-cast v$register, $enumType
                            """,
                        )
                    }
                }
            }
        }

        // endregion

        // The levels X refers to directly, such as the default, are resolved among the current levels.
        val constantNames = enumClass.fields.filter { it.type == enumType && AccessFlags.STATIC.isSet(it.accessFlags) }.map { it.name }.toSet()
        classDefForEach { classDef ->
            if (classDef.type == enumType) return@classDefForEach
            classDef.methods.forEach { method ->
                val instructions = method.implementation?.instructions ?: return@forEach
                val usesConstant = instructions.any { instruction ->
                    instruction.opcode == Opcode.SGET_OBJECT && instruction.getReference<FieldReference>().let {
                        it?.definingClass == enumType && it.name in constantNames
                    }
                }
                if (!usesConstant) return@forEach

                mutableClassDefBy(classDef).findMutableMethodOf(method).apply {
                    val mutableInstructions = implementation!!.instructions
                    (mutableInstructions.size - 1 downTo 0).forEach { index ->
                        val instruction = mutableInstructions[index]
                        val field = instruction.getReference<FieldReference>()
                        if (instruction.opcode != Opcode.SGET_OBJECT || field?.definingClass != enumType || field.name !in constantNames) return@forEach
                        val register = (instruction as OneRegisterInstruction).registerA
                        if (register > 255) return@forEach
                        replaceInstruction(index, "const-string v$register, \"${field.name}\"")
                        addInstructions(
                            index + 1,
                            """
                                invoke-static/range { v$register .. v$register }, $EXTENSION_CLASS_DESCRIPTOR->speedNamed(Ljava/lang/String;)Ljava/lang/Object;
                                move-result-object v$register
                                check-cast v$register, $enumType
                            """,
                        )
                    }
                }
            }
        }

        // The full screen player offers the levels of lists that are written down in its code:
        // the ones of its row of speeds, and the ones its speed button steps through. Each list
        // is made from an array of levels, and is replaced with the levels of the settings.
        classDefForEach { classDef ->
            if (classDef.type == enumType) return@classDefForEach
            val initializer = classDef.methods.firstOrNull { it.name == "<clinit>" } ?: return@classDefForEach
            val listsLevels = initializer.implementation?.instructions?.any { it.isArrayOf(enumType) } ?: false
            if (!listsLevels) return@classDefForEach

            mutableClassDefBy(classDef).findMutableMethodOf(initializer).apply {
                val mutableInstructions = implementation!!.instructions
                (mutableInstructions.size - 1 downTo 0).forEach { index ->
                    if (!mutableInstructions[index].isArrayOf(enumType)) return@forEach
                    // The array, the list made of it, and the register the list is moved to.
                    val listOf = mutableInstructions.getOrNull(index + 2) ?: return@forEach
                    val result = mutableInstructions.getOrNull(index + 3) ?: return@forEach
                    if (listOf.opcode != Opcode.INVOKE_STATIC || listOf.getReference<MethodReference>()?.returnType != "Ljava/util/List;") return@forEach
                    if (result.opcode != Opcode.MOVE_RESULT_OBJECT) return@forEach
                    val register = (result as OneRegisterInstruction).registerA
                    addInstructions(
                        index + 4,
                        """
                            invoke-static/range { v$register .. v$register }, $EXTENSION_CLASS_DESCRIPTOR->playerSpeeds(Ljava/util/List;)Ljava/util/List;
                            move-result-object v$register
                        """,
                    )
                }
            }
        }

        // endregion
    }
}

private fun Instruction.isArrayOf(elementType: String) =
    (opcode == Opcode.FILLED_NEW_ARRAY || opcode == Opcode.FILLED_NEW_ARRAY_RANGE) && getReference<TypeReference>()?.type == "[$elementType"
