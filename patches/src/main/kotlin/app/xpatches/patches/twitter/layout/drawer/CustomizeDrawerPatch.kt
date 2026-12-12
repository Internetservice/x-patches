/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.patches.twitter.layout.drawer

import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.util.findMutableMethodOf
import app.morphe.patcher.util.getReference
import app.morphe.util.setExtensionIsPatchIncluded
import app.xpatches.patches.twitter.misc.settings.DrawerContentFingerprint
import app.xpatches.patches.twitter.misc.settings.isDrawerEntryComposable
import app.xpatches.patches.twitter.misc.settings.itemListDrawerOrNull
import app.xpatches.patches.twitter.misc.settings.settingsPatch
import app.xpatches.patches.twitter.shared.Constants.COMPATIBILITY_X
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION_CLASS_DESCRIPTOR = "Lapp/xpatches/extension/twitter/patches/drawer/CustomizeDrawerPatch;"

@Suppress("unused")
val customizeDrawerPatch = bytecodePatch(
    name = "Customize side bar items",
    description = "Lets you hide entries of the side menu, such as Premium, Communities or Spaces, from the X Patches settings.",
) {
    compatibleWith(COMPATIBILITY_X)

    dependsOn(settingsPatch)

    execute {
        setExtensionIsPatchIncluded(EXTENSION_CLASS_DESCRIPTOR)

        // The composables emitting an entry, which are skipped for the hidden titles.
        val entryComposables = if (DrawerContentFingerprint.matchOrNull() != null) {
            // Up to 12.37 every entry of the drawer is a composable taking its title first,
            // the entries with and without a trailing badge are separate composables.
            DrawerContentFingerprint.originalMethod.implementation!!.instructions
                .mapNotNull { it.getReference<MethodReference>() }
                .filter { reference ->
                    reference.returnType == "V" &&
                            reference.parameterTypes.firstOrNull() == "Ljava/lang/String;" &&
                            reference.parameterTypes.size >= 7 &&
                            reference.parameterTypes.takeLast(2) == listOf("I", "I") &&
                            reference.parameterTypes.getOrNull(reference.parameterTypes.size - 3)?.endsWith("/Composer;") == true
                }
        } else {
            // Since 12.50 the drawer walks its item lists, and every kind of entry
            // resolves the title of the item and hands it to its composable.
            val drawer = itemListDrawerOrNull() ?: throw DrawerContentFingerprint.patchException()
            val instructions = drawer.content.originalMethod.implementation!!.instructions.toList()
            drawer.titleIndices.map { titleIndex ->
                instructions.drop(titleIndex + 1).firstNotNullOfOrNull { instruction ->
                    instruction.getReference<MethodReference>()?.takeIf {
                        (instruction.opcode == Opcode.INVOKE_STATIC || instruction.opcode == Opcode.INVOKE_STATIC_RANGE) &&
                                it.isDrawerEntryComposable()
                    }
                } ?: throw PatchException("Could not find the drawer entry composable of the title at $titleIndex")
            }
        }.distinctBy { "${it.definingClass}${it.name}${it.parameterTypes}" }

        if (entryComposables.isEmpty()) throw PatchException("Could not find the drawer item composables")

        entryComposables.forEach { reference ->
            val classDef = classDefBy(reference.definingClass)
            val method = classDef.methods.first {
                it.name == reference.name && it.parameterTypes == reference.parameterTypes
            }

            // The register of the title, counting the wide parameters before it twice.
            val titleRegister = method.parameterTypes
                .takeWhile { it.toString() != "Ljava/lang/String;" }
                .sumOf { it.registerWidth() }
            val parameterRegisters = method.parameterTypes.sumOf { it.registerWidth() }
            if (!AccessFlags.STATIC.isSet(method.accessFlags) || method.implementation!!.registerCount == parameterRegisters) {
                throw PatchException("Unexpected drawer entry composable: $reference")
            }

            mutableClassDefBy(classDef).findMutableMethodOf(method).addInstructionsWithLabels(
                0,
                """
                    invoke-static/range { p$titleRegister .. p$titleRegister }, $EXTENSION_CLASS_DESCRIPTOR->isHidden(Ljava/lang/String;)Z
                    move-result v0
                    if-eqz v0, :show
                    return-void
                    :show
                    nop
                """,
            )
        }
    }
}

/**
 * @return The number of registers a parameter of this type takes.
 */
private fun CharSequence.registerWidth() = if (toString() == "J" || toString() == "D") 2 else 1
