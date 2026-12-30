import org.gradle.api.artifacts.transform.CacheableTransform
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

buildscript {
    repositories { mavenCentral() }
    dependencies { classpath("org.ow2.asm:asm:9.9") }
}

/**
 * The native button peer can call AccessibleAction on the context without first
 * calling getAccessibleAction(). Refresh the shared bridge's action list at each
 * entry point, and reject disabled, removed and out-of-range actions.
 * Keep this patch pinned: a dependency upgrade must review the bridge again.
 */
@CacheableTransform
abstract class DesktopAccessibilityActions : TransformAction<TransformParameters.None> {
    @get:InputArtifact
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val input = inputArtifact.get().asFile
        if (!input.name.startsWith("ui-desktop-")) {
            outputs.file(input)
            return
        }
        check(input.name == "ui-desktop-1.13.0.jar") {
            "Review the desktop accessibility patch before changing the UI version"
        }
        val target = "androidx/compose/ui/platform/a11y/ComposeAccessible\$ComposeAccessibleComponent"
        var patchedClasses = 0
        ZipInputStream(input.inputStream().buffered()).use { source ->
            ZipOutputStream(outputs.file(input.name).outputStream().buffered()).use { output ->
                while (true) {
                    val entry = source.nextEntry ?: break
                    output.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                    if (entry.name == "$target.class") {
                        output.write(patchActions(source.readBytes(), target))
                        patchedClasses++
                    } else {
                        source.copyTo(output)
                    }
                    output.closeEntry()
                }
            }
        }
        check(patchedClasses == 1) { "Desktop accessibility bridge was not found" }
    }

    private fun patchActions(bytes: ByteArray, target: String): ByteArray {
        val reader = ClassReader(bytes)
        val writer = ClassWriter(reader, ClassWriter.COMPUTE_MAXS)
        var patchedMethods = 0
        val visitor = object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String,
                signature: String?, exceptions: Array<out String>?,
            ): MethodVisitor {
                val original = super.visitMethod(access, name, descriptor, signature, exceptions)
                val action = name == "doAccessibleAction" && descriptor == "(I)Z"
                val description = name == "getAccessibleActionDescription" && descriptor == "(I)Ljava/lang/String;"
                val count = name == "getAccessibleActionCount" && descriptor == "()I"
                val contains = name == "contains" && descriptor == "(Ljava/awt/Point;)Z"
                val role = name == "computeAccessibleRole" && descriptor == "()Ljavax/accessibility/AccessibleRole;"
                val hitTest = name == "getAccessibleAt" && descriptor == "(Ljava/awt/Point;)Ljavax/accessibility/Accessible;"
                if (!action && !description && !count && !contains && !role && !hitTest) return original
                patchedMethods++
                if (hitTest) {
                    // Replace the body: overlapping siblings are asked topmost first (AccessibleHitTest.at).
                    original.visitCode()
                    original.visitVarInsn(Opcodes.ALOAD, 0)
                    original.visitFieldInsn(Opcodes.GETFIELD, target, "this\$0", "Landroidx/compose/ui/platform/a11y/ComposeAccessible;")
                    original.visitVarInsn(Opcodes.ALOAD, 1)
                    original.visitMethodInsn(
                        Opcodes.INVOKESTATIC, "com/nuvio/app/core/accessibility/AccessibleHitTest",
                        "at", "(Ljavax/accessibility/Accessible;Ljava/awt/Point;)Ljavax/accessibility/Accessible;", false,
                    )
                    original.visitInsn(Opcodes.ARETURN)
                    original.visitMaxs(0, 0)
                    original.visitEnd()
                    return object : MethodVisitor(Opcodes.ASM9) {}
                }
                return object : MethodVisitor(Opcodes.ASM9, original) {
                    override fun visitCode() {
                        super.visitCode()
                        if (role) {
                            // Without a declared role, a clickable with text was reported as plain
                            // text, which macOS gives no press action. Report it as a button.
                            val keep = Label()
                            fun has(owner: String, getter: String) {
                                visitVarInsn(Opcodes.ALOAD, 0)
                                visitFieldInsn(Opcodes.GETFIELD, target, "this\$0", "Landroidx/compose/ui/platform/a11y/ComposeAccessible;")
                                visitMethodInsn(
                                    Opcodes.INVOKEVIRTUAL, "androidx/compose/ui/platform/a11y/ComposeAccessible",
                                    "getSemanticsConfig", "()Landroidx/compose/ui/semantics/SemanticsConfiguration;", false,
                                )
                                visitFieldInsn(Opcodes.GETSTATIC, owner, "INSTANCE", "L$owner;")
                                visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, getter, "()Landroidx/compose/ui/semantics/SemanticsPropertyKey;", false)
                                visitMethodInsn(
                                    Opcodes.INVOKEVIRTUAL, "androidx/compose/ui/semantics/SemanticsConfiguration",
                                    "contains", "(Landroidx/compose/ui/semantics/SemanticsPropertyKey;)Z", false,
                                )
                            }
                            has("androidx/compose/ui/semantics/DesktopSemanticsProperties", "getAwtRole")
                            visitJumpInsn(Opcodes.IFNE, keep)
                            has("androidx/compose/ui/semantics/SemanticsProperties", "getRole")
                            visitJumpInsn(Opcodes.IFNE, keep)
                            has("androidx/compose/ui/semantics/SemanticsActions", "getSetText")
                            visitJumpInsn(Opcodes.IFNE, keep)
                            has("androidx/compose/ui/semantics/SemanticsActions", "getOnClick")
                            visitJumpInsn(Opcodes.IFEQ, keep)
                            visitFieldInsn(Opcodes.GETSTATIC, "javax/accessibility/AccessibleRole", "PUSH_BUTTON", "Ljavax/accessibility/AccessibleRole;")
                            visitInsn(Opcodes.ARETURN)
                            visitLabel(keep)
                            visitFrame(Opcodes.F_SAME, 0, null, 0, null)
                            return
                        }
                        if (contains) {
                            // A popup's container spans the whole window. Letting it claim every
                            // point hid the controls under a tooltip from pointer hit tests.
                            val claim = Label()
                            visitVarInsn(Opcodes.ALOAD, 0)
                            visitFieldInsn(Opcodes.GETFIELD, target, "this\$0", "Landroidx/compose/ui/platform/a11y/ComposeAccessible;")
                            visitMethodInsn(
                                Opcodes.INVOKEVIRTUAL, "androidx/compose/ui/platform/a11y/ComposeAccessible",
                                "getSemanticsConfig", "()Landroidx/compose/ui/semantics/SemanticsConfiguration;", false,
                            )
                            visitFieldInsn(
                                Opcodes.GETSTATIC, "androidx/compose/ui/semantics/SemanticsProperties",
                                "INSTANCE", "Landroidx/compose/ui/semantics/SemanticsProperties;",
                            )
                            visitMethodInsn(
                                Opcodes.INVOKEVIRTUAL, "androidx/compose/ui/semantics/SemanticsProperties",
                                "getIsPopup", "()Landroidx/compose/ui/semantics/SemanticsPropertyKey;", false,
                            )
                            visitMethodInsn(
                                Opcodes.INVOKEVIRTUAL, "androidx/compose/ui/semantics/SemanticsConfiguration",
                                "contains", "(Landroidx/compose/ui/semantics/SemanticsPropertyKey;)Z", false,
                            )
                            visitJumpInsn(Opcodes.IFEQ, claim)
                            visitInsn(Opcodes.ICONST_0)
                            visitInsn(Opcodes.IRETURN)
                            visitLabel(claim)
                            visitFrame(Opcodes.F_SAME, 0, null, 0, null)
                            // A plain background or layout box does not answer for points either.
                            val decorative = Label()
                            visitVarInsn(Opcodes.ALOAD, 0)
                            visitFieldInsn(Opcodes.GETFIELD, target, "this\$0", "Landroidx/compose/ui/platform/a11y/ComposeAccessible;")
                            visitMethodInsn(
                                Opcodes.INVOKESTATIC, "com/nuvio/app/core/accessibility/AccessibleHitTest",
                                "claimsPoints", "(Ljavax/accessibility/Accessible;)Z", false,
                            )
                            visitJumpInsn(Opcodes.IFNE, decorative)
                            visitInsn(Opcodes.ICONST_0)
                            visitInsn(Opcodes.IRETURN)
                            visitLabel(decorative)
                            visitFrame(Opcodes.F_SAME, 0, null, 0, null)
                            return
                        }
                        if (count) {
                            visitVarInsn(Opcodes.ALOAD, 0)
                            visitMethodInsn(Opcodes.INVOKESPECIAL, target, "updateAccessibleActions", "()V", false)
                            return
                        }
                        val reject = Label()
                        val proceed = Label()
                        if (action) {
                            // A retained context must not activate a removed control.
                            visitVarInsn(Opcodes.ALOAD, 0)
                            visitFieldInsn(Opcodes.GETFIELD, target, "this\$0", "Landroidx/compose/ui/platform/a11y/ComposeAccessible;")
                            visitMethodInsn(
                                Opcodes.INVOKEVIRTUAL, "androidx/compose/ui/platform/a11y/ComposeAccessible",
                                "getAccessibleContext", "()Ljavax/accessibility/AccessibleContext;", false,
                            )
                            visitJumpInsn(Opcodes.IFNULL, reject)
                            // Removal can precede the bridge's next tree sync.
                            visitVarInsn(Opcodes.ALOAD, 0)
                            visitFieldInsn(Opcodes.GETFIELD, target, "this\$0", "Landroidx/compose/ui/platform/a11y/ComposeAccessible;")
                            visitMethodInsn(
                                Opcodes.INVOKEVIRTUAL, "androidx/compose/ui/platform/a11y/ComposeAccessible",
                                "getSemanticsNode", "()Landroidx/compose/ui/semantics/SemanticsNode;", false,
                            )
                            visitMethodInsn(
                                Opcodes.INVOKEVIRTUAL, "androidx/compose/ui/semantics/SemanticsNode",
                                "getLayoutInfo", "()Landroidx/compose/ui/layout/LayoutInfo;", false,
                            )
                            visitMethodInsn(
                                Opcodes.INVOKEINTERFACE, "androidx/compose/ui/layout/LayoutInfo",
                                "isAttached", "()Z", true,
                            )
                            visitJumpInsn(Opcodes.IFEQ, reject)
                            visitVarInsn(Opcodes.ALOAD, 0)
                            visitMethodInsn(Opcodes.INVOKEVIRTUAL, target, "isEnabled", "()Z", false)
                            visitJumpInsn(Opcodes.IFEQ, reject)
                        }
                        visitVarInsn(Opcodes.ILOAD, 1)
                        visitJumpInsn(Opcodes.IFLT, reject)
                        visitVarInsn(Opcodes.ILOAD, 1)
                        visitVarInsn(Opcodes.ALOAD, 0)
                        // This refreshes the list even if the action getter was never called.
                        visitMethodInsn(Opcodes.INVOKEVIRTUAL, target, "getAccessibleActionCount", "()I", false)
                        visitJumpInsn(Opcodes.IF_ICMPLT, proceed)
                        visitLabel(reject)
                        visitFrame(Opcodes.F_SAME, 0, null, 0, null)
                        visitInsn(if (action) Opcodes.ICONST_0 else Opcodes.ACONST_NULL)
                        visitInsn(if (action) Opcodes.IRETURN else Opcodes.ARETURN)
                        visitLabel(proceed)
                        visitFrame(Opcodes.F_SAME, 0, null, 0, null)
                    }
                }
            }
        }
        reader.accept(visitor, 0)
        check(patchedMethods == 6) { "Desktop accessibility action methods have changed" }
        return writer.toByteArray()
    }
}

val desktopActionsReady = Attribute.of("com.nuvio.desktop.actions-ready", Boolean::class.javaObjectType)
dependencies {
    artifactTypes.maybeCreate("jar").attributes.attribute(desktopActionsReady, false)
    registerTransform(DesktopAccessibilityActions::class) {
        from.attribute(Attribute.of("artifactType", String::class.java), "jar")
            .attribute(desktopActionsReady, false)
        to.attribute(Attribute.of("artifactType", String::class.java), "jar")
            .attribute(desktopActionsReady, true)
    }
}
configurations.configureEach {
    if (name in setOf(
            "desktopCompileClasspath", "desktopRuntimeClasspath",
            "desktopTestCompileClasspath", "desktopTestRuntimeClasspath",
        )
    ) {
        attributes.attribute(desktopActionsReady, true)
    }
}
