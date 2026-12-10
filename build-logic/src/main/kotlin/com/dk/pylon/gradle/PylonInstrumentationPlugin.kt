package com.dk.pylon.gradle

import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.FramesComputationMode
import com.android.build.api.instrumentation.InstrumentationParameters
import com.android.build.api.instrumentation.InstrumentationScope
import com.android.build.api.variant.AndroidComponentsExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

private const val SERVICE = "android/app/Service"
private const val RECEIVER = "android/content/BroadcastReceiver"
private const val PROVIDER = "android/content/ContentProvider"
private const val INJECTED = "com/dk/pylon/tracking/PylonInjected"

class PylonInstrumentationPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        val extension = project.extensions.create("pylon", PylonExtension::class.java)
        val androidComponents = project.extensions.getByType(AndroidComponentsExtension::class.java)
        androidComponents.onVariants { variant ->
            if (!extension.enabled) return@onVariants
            variant.instrumentation.transformClassesWith(
                PylonClassVisitorFactory::class.java,
                InstrumentationScope.PROJECT
            ) { }
            variant.instrumentation.setAsmFramesComputationMode(
                FramesComputationMode.COMPUTE_FRAMES_FOR_INSTRUMENTED_METHODS
            )
        }
    }
}

/**
 * Optional configuration for the Pylon instrumentation plugin.
 *
 * Debug and release variants are treated identically. Instrumentation is enabled
 * for every variant by default.
 *
 * ```kotlin
 * pylon {
 *     enabled = false // globally disable compile-time instrumentation
 * }
 * ```
 */
open class PylonExtension {

    /** Enables compile-time instrumentation for every variant. Defaults to `true`. */
    var enabled: Boolean = true
}

abstract class PylonClassVisitorFactory :
    AsmClassVisitorFactory<InstrumentationParameters.None> {

    override fun createClassVisitor(
        classContext: ClassContext,
        nextClassVisitor: ClassVisitor
    ): ClassVisitor = PylonClassVisitor(nextClassVisitor, classContext.currentClassData)

    override fun isInstrumentable(classData: ClassData): Boolean {
        return classData.superClasses.any {
            it == SERVICE || it == "android.app.Service" ||
                it == RECEIVER || it == "android.content.BroadcastReceiver" ||
                it == PROVIDER || it == "android.content.ContentProvider"
        }
    }
}

private class PylonClassVisitor(
    nextClassVisitor: ClassVisitor,
    private val classData: ClassData
) : ClassVisitor(Opcodes.ASM9, nextClassVisitor) {

    private var superName: String = "java/lang/Object"
    private var instrumentService = false
    private var instrumentReceiver = false
    private var instrumentProvider = false
    private var isAbstractClass = false
    private val methods = mutableSetOf<String>()

    override fun visit(
        version: Int,
        access: Int,
        name: String,
        signature: String?,
        superName: String?,
        interfaces: Array<out String>?
    ) {
        this.superName = superName ?: "java/lang/Object"
        isAbstractClass = access and Opcodes.ACC_ABSTRACT != 0
        instrumentService = classData.hasSuper(SERVICE)
        instrumentReceiver = classData.hasSuper(RECEIVER)
        instrumentProvider = classData.hasSuper(PROVIDER)
        super.visit(version, access, name, signature, superName, interfaces)
    }

    override fun visitMethod(
        access: Int,
        name: String,
        descriptor: String,
        signature: String?,
        exceptions: Array<out String>?
    ): MethodVisitor {
        methods += name + descriptor
        val next = super.visitMethod(access, name, descriptor, signature, exceptions)
        if (access and (Opcodes.ACC_ABSTRACT or Opcodes.ACC_NATIVE) != 0) return next

        val lifecycle = lifecycleOf(name, descriptor) ?: return next
        return object : MethodVisitor(Opcodes.ASM9, next) {
            override fun visitCode() {
                super.visitCode()
                when {
                    instrumentService -> injectService(this, lifecycle)
                    instrumentReceiver -> injectReceiver(this)
                    instrumentProvider -> injectProvider(this)
                }
            }
        }
    }

    override fun visitEnd() {
        if (instrumentService && !isAbstractClass) {
            addMissingServiceMethods()
        }
        super.visitEnd()
    }

    private fun lifecycleOf(name: String, descriptor: String): String? {
        if (instrumentService) {
            if (descriptor == "()V" && (name == "onCreate" || name == "onDestroy")) return name
            if (name == "onStartCommand" && descriptor == "(Landroid/content/Intent;II)I") return name
            if (name == "onBind" && descriptor == "(Landroid/content/Intent;)Landroid/os/IBinder;") return name
            if (name == "onUnbind" && descriptor == "(Landroid/content/Intent;)Z") return name
            if (name == "onRebind" && descriptor == "(Landroid/content/Intent;)V") return name
        }
        if (instrumentReceiver && name == "onReceive" &&
            descriptor == "(Landroid/content/Context;Landroid/content/Intent;)V"
        ) {
            return name
        }
        if (instrumentProvider && name == "onCreate" && descriptor == "()Z") {
            return name
        }
        return null
    }

    private fun addMissingServiceMethods() {
        if (!hasMethod("onCreate", "()V")) {
            writeMethod("onCreate", "()V") { mv ->
                mv.visitVarInsn(Opcodes.ALOAD, 0)
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "onCreate", "()V", false)
                injectService(mv, "onCreate")
                mv.visitInsn(Opcodes.RETURN)
            }
        }
        if (!hasMethod("onStartCommand", "(Landroid/content/Intent;II)I")) {
            writeMethod("onStartCommand", "(Landroid/content/Intent;II)I") { mv ->
                injectService(mv, "onStartCommand")
                mv.visitVarInsn(Opcodes.ALOAD, 0)
                mv.visitVarInsn(Opcodes.ALOAD, 1)
                mv.visitVarInsn(Opcodes.ILOAD, 2)
                mv.visitVarInsn(Opcodes.ILOAD, 3)
                mv.visitMethodInsn(
                    Opcodes.INVOKESPECIAL,
                    superName,
                    "onStartCommand",
                    "(Landroid/content/Intent;II)I",
                    false
                )
                mv.visitInsn(Opcodes.IRETURN)
            }
        }
        if (!hasMethod("onBind", "(Landroid/content/Intent;)Landroid/os/IBinder;")) {
            writeMethod("onBind", "(Landroid/content/Intent;)Landroid/os/IBinder;") { mv ->
                injectService(mv, "onBind")
                mv.visitVarInsn(Opcodes.ALOAD, 0)
                mv.visitVarInsn(Opcodes.ALOAD, 1)
                mv.visitMethodInsn(
                    Opcodes.INVOKESPECIAL,
                    superName,
                    "onBind",
                    "(Landroid/content/Intent;)Landroid/os/IBinder;",
                    false
                )
                mv.visitInsn(Opcodes.ARETURN)
            }
        }
        if (!hasMethod("onUnbind", "(Landroid/content/Intent;)Z")) {
            writeMethod("onUnbind", "(Landroid/content/Intent;)Z") { mv ->
                injectService(mv, "onUnbind")
                mv.visitVarInsn(Opcodes.ALOAD, 0)
                mv.visitVarInsn(Opcodes.ALOAD, 1)
                mv.visitMethodInsn(
                    Opcodes.INVOKESPECIAL,
                    superName,
                    "onUnbind",
                    "(Landroid/content/Intent;)Z",
                    false
                )
                mv.visitInsn(Opcodes.IRETURN)
            }
        }
        if (!hasMethod("onRebind", "(Landroid/content/Intent;)V")) {
            writeMethod("onRebind", "(Landroid/content/Intent;)V") { mv ->
                injectService(mv, "onRebind")
                mv.visitVarInsn(Opcodes.ALOAD, 0)
                mv.visitVarInsn(Opcodes.ALOAD, 1)
                mv.visitMethodInsn(
                    Opcodes.INVOKESPECIAL,
                    superName,
                    "onRebind",
                    "(Landroid/content/Intent;)V",
                    false
                )
                mv.visitInsn(Opcodes.RETURN)
            }
        }
        if (!hasMethod("onDestroy", "()V")) {
            writeMethod("onDestroy", "()V") { mv ->
                injectService(mv, "onDestroy")
                mv.visitVarInsn(Opcodes.ALOAD, 0)
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "onDestroy", "()V", false)
                mv.visitInsn(Opcodes.RETURN)
            }
        }
    }

    private fun writeMethod(
        name: String,
        descriptor: String,
        body: (MethodVisitor) -> Unit
    ) {
        val mv = super.visitMethod(Opcodes.ACC_PUBLIC, name, descriptor, null, null)
        mv.visitCode()
        body(mv)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
        methods += name + descriptor
    }

    private fun hasMethod(name: String, descriptor: String): Boolean =
        methods.contains(name + descriptor)
}

private fun ClassData.hasSuper(name: String): Boolean =
    superClasses.any { it == name || it == name.replace('/', '.') }

private fun injectService(mv: MethodVisitor, lifecycle: String) {
    mv.visitVarInsn(Opcodes.ALOAD, 0)
    mv.visitLdcInsn(lifecycle)
    mv.visitMethodInsn(
        Opcodes.INVOKESTATIC,
        INJECTED,
        "service",
        "(Landroid/app/Service;Ljava/lang/String;)V",
        false
    )
}

private fun injectReceiver(mv: MethodVisitor) {
    mv.visitVarInsn(Opcodes.ALOAD, 0)
    mv.visitVarInsn(Opcodes.ALOAD, 2)
    mv.visitMethodInsn(
        Opcodes.INVOKESTATIC,
        INJECTED,
        "receiver",
        "(Landroid/content/BroadcastReceiver;Landroid/content/Intent;)V",
        false
    )
}

private fun injectProvider(mv: MethodVisitor) {
    mv.visitVarInsn(Opcodes.ALOAD, 0)
    mv.visitMethodInsn(
        Opcodes.INVOKESTATIC,
        INJECTED,
        "provider",
        "(Landroid/content/ContentProvider;)V",
        false
    )
}
