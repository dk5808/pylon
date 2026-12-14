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
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

private const val SERVICE = "android/app/Service"
private const val RECEIVER = "android/content/BroadcastReceiver"
private const val PROVIDER = "android/content/ContentProvider"
private const val INJECTED = "com/dk/pylon/tracking/PylonInjected"
private const val LEAK_PROBE = "com/dk/pylon/tracking/memory/PylonLeakProbe"

private val INTERESTING_FIELD_DESCRIPTORS = setOf(
    "Landroid/app/Activity;",
    "Landroidx/fragment/app/Fragment;",
    "Landroid/view/View;",
    "Landroid/content/Context;",
    "Landroid/app/Service;",
    "Landroid/app/Dialog;",
    "Landroid/view/Window;",
    "Landroid/os/Handler;",
    "Ljava/lang/Runnable;",
    "Ljava/lang/Thread;",
    "Landroid/content/BroadcastReceiver;",
    "Landroid/view/View\$OnClickListener;",
    "Landroid/view/View\$OnLongClickListener;",
    "Landroid/view/View\$OnTouchListener;",
    "Landroid/view/View\$OnAttachStateChangeListener;",
    "Landroid/view/ViewTreeObserver\$OnGlobalLayoutListener;"
)

private val IGNORED_STATIC_FIELD_DESCRIPTORS = setOf(
    "Ljava/lang/String;",
    "Ljava/lang/CharSequence;",
    "Ljava/lang/StringBuilder;",
    "Ljava/lang/Class;"
)

private val EXECUTOR_OWNERS = setOf(
    "java/util/concurrent/Executor",
    "java/util/concurrent/ExecutorService",
    "java/util/concurrent/ScheduledExecutorService",
    "java/util/concurrent/AbstractExecutorService",
    "java/util/concurrent/ThreadPoolExecutor",
    "java/util/concurrent/ScheduledThreadPoolExecutor",
    "java/util/concurrent/ForkJoinPool"
)

class PylonInstrumentationPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        val extension = project.extensions.create("pylon", PylonExtension::class.java)
        val androidComponents = project.extensions.getByType(AndroidComponentsExtension::class.java)
        androidComponents.onVariants { variant ->
            if (!extension.enabled) return@onVariants
            val leakProbeEnabled = extension.leakProbe &&
                (!extension.leakProbeDebugOnly || variant.debuggable)
            variant.instrumentation.transformClassesWith(
                PylonClassVisitorFactory::class.java,
                InstrumentationScope.PROJECT
            ) { parameters ->
                parameters.leakProbeEnabled.set(leakProbeEnabled)
            }
            variant.instrumentation.setAsmFramesComputationMode(
                FramesComputationMode.COMPUTE_FRAMES_FOR_INSTRUMENTED_METHODS
            )
        }
    }
}

/**
 * Optional configuration for the Pylon instrumentation plugin.
 *
 * Debug and release variants are treated identically for component tracking.
 * The leak reference probe is enabled by default only for debuggable variants
 * so a release build that does not depend on Pylon never receives references
 * to `PylonLeakProbe`.
 *
 * ```kotlin
 * pylon {
 *     enabled = false // globally disable compile-time instrumentation
 *     leakProbe = false // disable the lightweight leak reference probe
 *     leakProbeDebugOnly = true
 * }
 * ```
 */
open class PylonExtension {

    /** Enables compile-time instrumentation for every variant. Defaults to `true`. */
    var enabled: Boolean = true

    /** Enables the lightweight AOP leak reference probe. Defaults to `true`. */
    var leakProbe: Boolean = true

    /**
     * Restricts the leak reference probe to debuggable variants. Defaults to
     * `true`; host modules without Pylon in release must keep this enabled.
     */
    var leakProbeDebugOnly: Boolean = true
}

interface PylonParameters : InstrumentationParameters {
    @get:Input
    val leakProbeEnabled: Property<Boolean>
}

abstract class PylonClassVisitorFactory :
    AsmClassVisitorFactory<PylonParameters> {

    override fun createClassVisitor(
        classContext: ClassContext,
        nextClassVisitor: ClassVisitor
    ): ClassVisitor = PylonClassVisitor(
        nextClassVisitor = nextClassVisitor,
        classData = classContext.currentClassData,
        probeEnabled = parameters.get().leakProbeEnabled.get()
    )

    override fun isInstrumentable(classData: ClassData): Boolean {
        if (isComponent(classData)) return true
        if (!parameters.get().leakProbeEnabled.get()) return false
        val name = classData.className.replace('/', '.')
        if (name.startsWith("com.dk.pylon.")) return false
        if (name.endsWith(".R") || name.contains(".R$") || name.endsWith(".BuildConfig")) {
            return false
        }
        return true
    }

    private fun isComponent(classData: ClassData): Boolean =
        classData.superClasses.any {
            it == SERVICE || it == "android.app.Service" ||
                it == RECEIVER || it == "android.content.BroadcastReceiver" ||
                it == PROVIDER || it == "android.content.ContentProvider"
        }
}

private class PylonClassVisitor(
    nextClassVisitor: ClassVisitor,
    private val classData: ClassData,
    private val probeEnabled: Boolean
) : ClassVisitor(Opcodes.ASM9, nextClassVisitor) {

    private var superName: String = "java/lang/Object"
    private var className: String = ""
    private var instrumentService = false
    private var instrumentReceiver = false
    private var instrumentProvider = false
    private var isAbstractClass = false
    private var probeActive = false
    private val methods = mutableSetOf<String>()

    override fun visit(
        version: Int,
        access: Int,
        name: String,
        signature: String?,
        superName: String?,
        interfaces: Array<out String>?
    ) {
        this.className = name
        this.superName = superName ?: "java/lang/Object"
        isAbstractClass = access and Opcodes.ACC_ABSTRACT != 0
        instrumentService = classData.hasSuper(SERVICE)
        instrumentReceiver = classData.hasSuper(RECEIVER)
        instrumentProvider = classData.hasSuper(PROVIDER)
        probeActive = probeEnabled &&
            access and (Opcodes.ACC_INTERFACE or Opcodes.ACC_ANNOTATION) == 0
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

        val lifecycle = lifecycleOf(name, descriptor)
        if (lifecycle == null && !probeActive) return next
        return PylonMethodVisitor(
            next = next,
            methodName = name,
            lifecycle = lifecycle
        )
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

    private inner class PylonMethodVisitor(
        next: MethodVisitor,
        private val methodName: String,
        private val lifecycle: String?
    ) : MethodVisitor(Opcodes.ASM9, next) {

        private var currentLine = 0

        override fun visitLineNumber(line: Int, start: Label) {
            currentLine = line
            super.visitLineNumber(line, start)
        }

        override fun visitCode() {
            super.visitCode()
            val lifecycleName = lifecycle ?: return
            when {
                instrumentService -> injectService(this, lifecycleName)
                instrumentReceiver -> injectReceiver(this)
                instrumentProvider -> injectProvider(this)
            }
        }

        override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
            if (probeActive) {
                if (opcode == Opcodes.PUTSTATIC &&
                    shouldTrackStaticField(descriptor)
                ) {
                    super.visitInsn(Opcodes.DUP)
                    super.visitFieldInsn(opcode, owner, name, descriptor)
                    super.visitLdcInsn(owner.replace('/', '.'))
                    super.visitLdcInsn(name)
                    super.visitLdcInsn(site())
                    super.visitMethodInsn(
                        Opcodes.INVOKESTATIC,
                        LEAK_PROBE,
                        "onStaticFieldWrite",
                        "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
                        false
                    )
                    return
                }
                if (opcode == Opcodes.PUTFIELD &&
                    shouldTrackInstanceField(name, descriptor)
                ) {
                    super.visitInsn(Opcodes.DUP2)
                    super.visitFieldInsn(opcode, owner, name, descriptor)
                    super.visitLdcInsn(owner.replace('/', '.'))
                    super.visitLdcInsn(name)
                    super.visitLdcInsn(site())
                    super.visitMethodInsn(
                        Opcodes.INVOKESTATIC,
                        LEAK_PROBE,
                        "onInstanceFieldWrite",
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
                        false
                    )
                    return
                }
            }
            super.visitFieldInsn(opcode, owner, name, descriptor)
        }

        override fun visitMethodInsn(
            opcode: Int,
            owner: String,
            name: String,
            descriptor: String,
            isInterface: Boolean
        ) {
            if (probeActive) {
                val replacement = probeReplacement(opcode, owner, name, descriptor)
                if (replacement != null) {
                    super.visitLdcInsn(site())
                    super.visitMethodInsn(
                        Opcodes.INVOKESTATIC,
                        LEAK_PROBE,
                        replacement.first,
                        replacement.second,
                        false
                    )
                    return
                }
            }
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface)
        }

        private fun site(): String {
            val dotted = className.replace('/', '.')
            return if (currentLine > 0) {
                "$dotted#$methodName:$currentLine"
            } else {
                "$dotted#$methodName"
            }
        }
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

private fun isReferenceDescriptor(descriptor: String): Boolean =
    descriptor.startsWith("L") || descriptor.startsWith("[")

private fun shouldTrackStaticField(descriptor: String): Boolean {
    if (!isReferenceDescriptor(descriptor)) return false
    if (descriptor in IGNORED_STATIC_FIELD_DESCRIPTORS) return false
    return true
}

private fun shouldTrackInstanceField(name: String, descriptor: String): Boolean {
    if (!isReferenceDescriptor(descriptor)) return false
    if (descriptor in INTERESTING_FIELD_DESCRIPTORS) return true
    if (descriptor.startsWith("L") &&
        (name.startsWith("this\$") || name.startsWith("val\$") || name.startsWith("arg\$"))
    ) {
        return true
    }
    return false
}

private fun isViewLikeOwner(owner: String): Boolean =
    owner == "android/view/View" ||
        owner.startsWith("android/view/") ||
        owner.startsWith("android/widget/") ||
        owner.startsWith("androidx/appcompat/widget/") ||
        owner.startsWith("com/google/android/material/")

private fun probeReplacement(
    opcode: Int,
    owner: String,
    name: String,
    descriptor: String
): Pair<String, String>? {
    if (opcode != Opcodes.INVOKEVIRTUAL && opcode != Opcodes.INVOKEINTERFACE) return null

    if (owner == "android/os/Handler" && opcode == Opcodes.INVOKEVIRTUAL) {
        if (name == "post" && descriptor == "(Ljava/lang/Runnable;)Z") {
            return "post" to "(Landroid/os/Handler;Ljava/lang/Runnable;Ljava/lang/String;)Z"
        }
        if (name == "postDelayed" && descriptor == "(Ljava/lang/Runnable;J)Z") {
            return "postDelayed" to
                "(Landroid/os/Handler;Ljava/lang/Runnable;JLjava/lang/String;)Z"
        }
    }

    if (isViewLikeOwner(owner) && opcode == Opcodes.INVOKEVIRTUAL) {
        when {
            name == "post" && descriptor == "(Ljava/lang/Runnable;)Z" -> {
                return "post" to
                    "(Landroid/view/View;Ljava/lang/Runnable;Ljava/lang/String;)Z"
            }

            name == "postDelayed" && descriptor == "(Ljava/lang/Runnable;J)Z" -> {
                return "postDelayed" to
                    "(Landroid/view/View;Ljava/lang/Runnable;JLjava/lang/String;)Z"
            }

            name == "setOnClickListener" &&
                descriptor == "(Landroid/view/View\$OnClickListener;)V" -> {
                return "setOnClickListener" to
                    "(Landroid/view/View;Landroid/view/View\$OnClickListener;Ljava/lang/String;)V"
            }

            name == "setOnLongClickListener" &&
                descriptor == "(Landroid/view/View\$OnLongClickListener;)V" -> {
                return "setOnLongClickListener" to
                    "(Landroid/view/View;Landroid/view/View\$OnLongClickListener;Ljava/lang/String;)V"
            }

            name == "setOnTouchListener" &&
                descriptor == "(Landroid/view/View\$OnTouchListener;)V" -> {
                return "setOnTouchListener" to
                    "(Landroid/view/View;Landroid/view/View\$OnTouchListener;Ljava/lang/String;)V"
            }

            name == "addOnAttachStateChangeListener" &&
                descriptor == "(Landroid/view/View\$OnAttachStateChangeListener;)V" -> {
                return "addOnAttachStateChangeListener" to
                    "(Landroid/view/View;Landroid/view/View\$OnAttachStateChangeListener;Ljava/lang/String;)V"
            }
        }
    }

    if (owner == "android/view/ViewTreeObserver" &&
        name == "addOnGlobalLayoutListener" &&
        descriptor == "(Landroid/view/ViewTreeObserver\$OnGlobalLayoutListener;)V"
    ) {
        return "addOnGlobalLayoutListener" to
            "(Landroid/view/ViewTreeObserver;Landroid/view/ViewTreeObserver\$OnGlobalLayoutListener;Ljava/lang/String;)V"
    }

    if (owner in EXECUTOR_OWNERS &&
        name == "execute" &&
        descriptor == "(Ljava/lang/Runnable;)V"
    ) {
        return "execute" to
            "(Ljava/util/concurrent/Executor;Ljava/lang/Runnable;Ljava/lang/String;)V"
    }
    return null
}
