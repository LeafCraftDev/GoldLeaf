package dev.leafcraft.goldleaf.compat.intake;

import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassElement;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.PseudoInstruction;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.BranchInstruction;
import java.lang.classfile.instruction.DiscontinuedInstruction;
import java.lang.classfile.instruction.IncrementInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LocalVariable;
import java.lang.classfile.instruction.LocalVariableType;
import java.lang.classfile.instruction.LookupSwitchInstruction;
import java.lang.classfile.instruction.MonitorInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.classfile.instruction.StackInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.classfile.instruction.TableSwitchInstruction;
import java.lang.classfile.instruction.ThrowInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Strictly bounded JDK 25 {@code java.lang.classfile} tail-continuation eligibility verifier
 * ({@code goldleaf-ADR-044} §5.3, {@code COMPAT-05}, {@code S-004}).
 *
 * <p>Accepts <em>exclusively</em> {@code void}-returning methods containing a single cross-region
 * teleport call site where static analysis proves:</p>
 * <ol>
 *   <li>Return type is {@code V} (no consumed return value crossing regions).</li>
 *   <li>Exactly one synchronous {@code Entity#teleport} / {@code Player#teleport} call site.</li>
 *   <li>Zero enclosing {@code synchronized} modifiers or {@code MONITORENTER}/{@code MONITOREXIT}
 *       instructions.</li>
 *   <li>Zero {@code try/catch} exception handlers spanning the method body.</li>
 *   <li>All parameters / live-out values crossing the split are primitives, immutable types
 *       ({@code String}, {@code UUID}, {@code Location}), or the target entity itself.</li>
 * </ol>
 * <p>All other synchronous cross-region control-flow patterns fail closed with
 * {@code COMPAT_UNLIFTABLE_SYNC_CONTINUATION} ({@code S-004}).</p>
 */
public final class BoundedTailContinuationLifter {

    public static final String CODE_UNLIFTABLE = "COMPAT_UNLIFTABLE_SYNC_CONTINUATION";

    private static final String DESC_TELEPORT_1 = "(Lorg/bukkit/Location;)Z";
    private static final String DESC_TELEPORT_2 =
        "(Lorg/bukkit/Location;Lorg/bukkit/event/player/PlayerTeleportEvent$TeleportCause;)Z";
    private static final ClassDesc CD_CONTINUATION_BRIDGE =
        ClassDesc.ofInternalName("dev/leafcraft/goldleaf/compat/intake/GoldLeafContinuationBridge");
    private static final ClassDesc CD_LAMBDA_METAFACTORY =
        ClassDesc.ofInternalName("java/lang/invoke/LambdaMetafactory");
    private static final MethodTypeDesc MTD_METAFACTORY = MethodTypeDesc.ofDescriptor(
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
            + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
            + "Ljava/lang/invoke/CallSite;"
    );
    private static final DirectMethodHandleDesc BSM_LAMBDA_METAFACTORY = MethodHandleDesc.ofMethod(
        DirectMethodHandleDesc.Kind.STATIC,
        CD_LAMBDA_METAFACTORY,
        "metafactory",
        MTD_METAFACTORY
    );
    private static final MethodTypeDesc MTD_RUNNABLE_RUN = MethodTypeDesc.ofDescriptor("()V");
    private static final MethodTypeDesc MTD_BRIDGE_1 = MethodTypeDesc.ofDescriptor(
        "(Lorg/bukkit/entity/Entity;Lorg/bukkit/Location;Ljava/lang/Runnable;)V"
    );
    private static final MethodTypeDesc MTD_BRIDGE_2 = MethodTypeDesc.ofDescriptor(
        "(Lorg/bukkit/entity/Entity;Lorg/bukkit/Location;Lorg/bukkit/event/player/PlayerTeleportEvent$TeleportCause;Ljava/lang/Runnable;)V"
    );

    public record LiftAssessment(
        String className,
        String methodName,
        String descriptor,
        boolean eligible,
        @Nullable String rejectionCode,
        @Nullable String rejectionReason
    ) {
        public static LiftAssessment eligible(
            final String className,
            final String methodName,
            final String descriptor
        ) {
            return new LiftAssessment(className, methodName, descriptor, true, null, null);
        }

        public static LiftAssessment rejected(
            final String className,
            final String methodName,
            final String descriptor,
            final String reason
        ) {
            return new LiftAssessment(className, methodName, descriptor, false, CODE_UNLIFTABLE, reason);
        }
    }

    private BoundedTailContinuationLifter() {
    }

    /**
     * Inspects all methods in {@code classBytes} via JDK 25 {@link ClassFile} and assesses every
     * method containing synchronous {@code teleport} call sites for bounded tail-continuation lifting.
     */
    public static List<LiftAssessment> assessClass(final byte[] classBytes) {
        Objects.requireNonNull(classBytes, "classBytes");
        final ClassModel model = ClassFile.of().parse(classBytes);
        final String className = model.thisClass().asInternalName().replace('/', '.');
        final List<LiftAssessment> results = new ArrayList<>();

        for (final MethodModel method : model.methods()) {
            final CodeModel code = method.code().orElse(null);
            if (code == null) {
                continue;
            }
            int teleportCalls = 0;
            boolean hasMonitor = method.flags().has(AccessFlag.SYNCHRONIZED);
            for (final CodeElement el : code) {
                if (el instanceof MonitorInstruction) {
                    hasMonitor = true;
                } else if (el instanceof InvokeInstruction inv) {
                    final String name = inv.name().stringValue();
                    final String owner = inv.owner().asInternalName();
                    if ("teleport".equals(name)
                        && (owner.endsWith("/Entity") || owner.endsWith("/Player") || owner.endsWith("/LivingEntity"))) {
                        teleportCalls++;
                    }
                }
            }
            if (teleportCalls == 0) {
                continue;
            }

            final String mName = method.methodName().stringValue();
            final String desc = method.methodType().stringValue();

            if (!desc.endsWith(")V")) {
                results.add(LiftAssessment.rejected(
                    className, mName, desc,
                    "Method returns non-void type; return value cannot cross an async region split"
                ));
                continue;
            }
            if (teleportCalls > 1) {
                results.add(LiftAssessment.rejected(
                    className, mName, desc,
                    "Method contains " + teleportCalls + " teleport call sites (max 1 allowed for bounded tail lift)"
                ));
                continue;
            }
            if (hasMonitor) {
                results.add(LiftAssessment.rejected(
                    className, mName, desc,
                    "Method holds a synchronized monitor across teleport call site"
                ));
                continue;
            }
            if (!code.exceptionHandlers().isEmpty()) {
                results.add(LiftAssessment.rejected(
                    className, mName, desc,
                    "Method has try/catch exception handlers spanning the split"
                ));
                continue;
            }
            if (hasMutableNonThreadSafeParameter(desc)) {
                results.add(LiftAssessment.rejected(
                    className, mName, desc,
                    "Method captures mutable non-thread-safe parameter type across continuation boundary"
                ));
                continue;
            }
            results.add(LiftAssessment.eligible(className, mName, desc));
        }

        return results;
    }

    private record LiftPlan(
        MethodModel method,
        String syntheticTailName,
        boolean isStatic,
        MethodTypeDesc methodDesc,
        String teleportDesc,
        List<CodeElement> prefixElements,
        List<CodeElement> tailElements
    ) {
    }

    /**
     * Rewrites strictly straight-line eligible {@code void} methods in {@code classBytes} so any
     * post-{@code teleport} tail runs via {@link GoldLeafContinuationBridge#teleportThenRun}.
     * Returns {@code null} if no method in the class qualifies for lifting.
     */
    public static byte @Nullable [] liftEligibleVoidTails(final ClassFile cf, final byte[] classBytes) {
        Objects.requireNonNull(cf, "cf");
        Objects.requireNonNull(classBytes, "classBytes");
        final ClassModel model = cf.parse(classBytes);
        final ClassDesc thisClassDesc = model.thisClass().asSymbol();
        final Map<String, LiftPlan> plansByKey = new LinkedHashMap<>();
        int synthIndex = 0;

        for (final MethodModel method : model.methods()) {
            final LiftPlan plan = buildStraightLineLiftPlan(method, synthIndex);
            if (plan != null) {
                plansByKey.put(methodKey(method), plan);
                synthIndex++;
            }
        }
        if (plansByKey.isEmpty()) {
            return null;
        }

        final ClassTransform transform = new ClassTransform() {
            @Override
            public void accept(final ClassBuilder builder, final ClassElement element) {
                if (element instanceof MethodModel mm) {
                    final LiftPlan plan = plansByKey.get(methodKey(mm));
                    if (plan != null) {
                        builder.transformMethod(mm, (mb, me) -> {
                            if (me instanceof CodeModel) {
                                mb.withCode(cb -> emitLiftedWrapperCode(cb, thisClassDesc, plan));
                            } else {
                                mb.with(me);
                            }
                        });
                        return;
                    }
                }
                builder.with(element);
            }

            @Override
            public void atEnd(final ClassBuilder builder) {
                for (final LiftPlan plan : plansByKey.values()) {
                    final int flags = AccessFlag.PRIVATE.mask()
                        | AccessFlag.SYNTHETIC.mask()
                        | (plan.isStatic() ? AccessFlag.STATIC.mask() : 0);
                    builder.withMethodBody(plan.syntheticTailName(), plan.methodDesc(), flags, cb -> {
                        for (final CodeElement el : plan.tailElements()) {
                            cb.with(el);
                        }
                    });
                }
            }
        };

        return cf.transformClass(model, transform);
    }

    private static void emitLiftedWrapperCode(
        final java.lang.classfile.CodeBuilder cb,
        final ClassDesc thisClassDesc,
        final LiftPlan plan
    ) {
        for (final CodeElement el : plan.prefixElements()) {
            cb.with(el);
        }

        // Capture `this` (if instance method) + all method parameters in order into a Runnable lambda.
        final List<ClassDesc> capturedTypes = new ArrayList<>();
        int slot = 0;
        if (!plan.isStatic()) {
            cb.aload(0);
            capturedTypes.add(thisClassDesc);
            slot = 1;
        }
        for (final ClassDesc param : plan.methodDesc().parameterList()) {
            final TypeKind tk = TypeKind.from(param);
            cb.loadLocal(tk, slot);
            capturedTypes.add(param);
            slot += tk.slotSize();
        }

        final MethodTypeDesc invokedType = MethodTypeDesc.of(
            ClassDesc.ofInternalName("java/lang/Runnable"),
            capturedTypes
        );
        final DirectMethodHandleDesc implHandle = MethodHandleDesc.ofMethod(
            plan.isStatic() ? DirectMethodHandleDesc.Kind.STATIC : DirectMethodHandleDesc.Kind.SPECIAL,
            thisClassDesc,
            plan.syntheticTailName(),
            plan.methodDesc()
        );
        final DynamicCallSiteDesc callSite = DynamicCallSiteDesc.of(
            BSM_LAMBDA_METAFACTORY,
            "run",
            invokedType,
            MTD_RUNNABLE_RUN,
            implHandle,
            MTD_RUNNABLE_RUN
        );
        cb.invokedynamic(callSite);

        final MethodTypeDesc bridgeDesc = DESC_TELEPORT_2.equals(plan.teleportDesc()) ? MTD_BRIDGE_2 : MTD_BRIDGE_1;
        cb.invokestatic(CD_CONTINUATION_BRIDGE, "teleportThenRun", bridgeDesc);
        cb.return_();
    }

    private static @Nullable LiftPlan buildStraightLineLiftPlan(final MethodModel method, final int index) {
        final String mName = method.methodName().stringValue();
        if ("<init>".equals(mName) || "<clinit>".equals(mName)) {
            return null;
        }
        final String desc = method.methodType().stringValue();
        if (!desc.endsWith(")V") || method.flags().has(AccessFlag.SYNCHRONIZED) || hasMutableNonThreadSafeParameter(desc)) {
            return null;
        }
        final CodeModel code = method.code().orElse(null);
        if (code == null || !code.exceptionHandlers().isEmpty()) {
            return null;
        }

        final List<CodeElement> elements = code.elementList();
        int teleportIdx = -1;
        String teleportDesc = null;

        for (int i = 0; i < elements.size(); i++) {
            final CodeElement el = elements.get(i);
            if (el instanceof MonitorInstruction
                || el instanceof BranchInstruction
                || el instanceof LookupSwitchInstruction
                || el instanceof TableSwitchInstruction
                || el instanceof ThrowInstruction
                || el instanceof DiscontinuedInstruction) {
                return null;
            }
            if (el instanceof InvokeInstruction inv) {
                final String name = inv.name().stringValue();
                final String owner = inv.owner().asInternalName();
                if ("teleport".equals(name)
                    && (owner.endsWith("/Entity") || owner.endsWith("/Player") || owner.endsWith("/LivingEntity"))) {
                    if (teleportIdx >= 0) {
                        return null;
                    }
                    final String invDesc = inv.type().stringValue();
                    if (!DESC_TELEPORT_1.equals(invDesc) && !DESC_TELEPORT_2.equals(invDesc)) {
                        return null;
                    }
                    teleportIdx = i;
                    teleportDesc = invDesc;
                }
            }
        }
        if (teleportIdx < 0 || teleportDesc == null) {
            return null;
        }

        // Ensure no local-variable mutations occur before the teleport site so tail only reads parameters/`this`.
        for (int i = 0; i < teleportIdx; i++) {
            final CodeElement el = elements.get(i);
            if (el instanceof StoreInstruction || el instanceof IncrementInstruction) {
                return null;
            }
        }

        // Next real instruction after teleport must be POP (unused boolean result).
        int popIdx = -1;
        for (int i = teleportIdx + 1; i < elements.size(); i++) {
            final CodeElement el = elements.get(i);
            if (el instanceof PseudoInstruction) {
                continue;
            }
            if (el instanceof StackInstruction stack && stack.opcode() == Opcode.POP) {
                popIdx = i;
            }
            break;
        }
        if (popIdx < 0) {
            return null;
        }

        // Collect tail instructions after POP; require at least one real instruction before RETURN.
        final List<CodeElement> prefix = new ArrayList<>();
        for (int i = 0; i < teleportIdx; i++) {
            final CodeElement el = elements.get(i);
            if (!(el instanceof LocalVariable || el instanceof LocalVariableType)) {
                prefix.add(el);
            }
        }

        final List<CodeElement> tail = new ArrayList<>();
        int realTailOpsBeforeReturn = 0;
        boolean sawReturn = false;
        for (int i = popIdx + 1; i < elements.size(); i++) {
            final CodeElement el = elements.get(i);
            if (el instanceof LocalVariable || el instanceof LocalVariableType) {
                continue;
            }
            if (el instanceof ReturnInstruction) {
                sawReturn = true;
            } else if (el instanceof Instruction) {
                realTailOpsBeforeReturn++;
            }
            tail.add(el);
        }
        if (!sawReturn || realTailOpsBeforeReturn == 0) {
            return null;
        }

        final String sanitized = mName.replaceAll("[^A-Za-z0-9_]", "_");
        return new LiftPlan(
            method,
            "goldleaf$tail$" + sanitized + "$" + index,
            method.flags().has(AccessFlag.STATIC),
            method.methodTypeSymbol(),
            teleportDesc,
            List.copyOf(prefix),
            List.copyOf(tail)
        );
    }

    private static String methodKey(final MethodModel method) {
        return method.methodName().stringValue() + method.methodType().stringValue();
    }

    private static boolean hasMutableNonThreadSafeParameter(final String descriptor) {
        final int closeIdx = descriptor.indexOf(')');
        if (closeIdx <= 1) {
            return false;
        }
        final String params = descriptor.substring(1, closeIdx);
        int i = 0;
        while (i < params.length()) {
            final char c = params.charAt(i);
            if (c == 'L') {
                final int semi = params.indexOf(';', i);
                if (semi < 0) {
                    return true;
                }
                final String internal = params.substring(i + 1, semi);
                if (!isAllowedLiveOutType(internal)) {
                    return true;
                }
                i = semi + 1;
            } else if (c == '[') {
                // Mutable array parameter crossing a region split is unsafe.
                return true;
            } else {
                i++;
            }
        }
        return false;
    }

    private static boolean isAllowedLiveOutType(final String internalName) {
        return internalName.equals("java/lang/String")
            || internalName.equals("java/util/UUID")
            || internalName.equals("org/bukkit/Location")
            || internalName.equals("org/bukkit/World")
            || internalName.equals("org/bukkit/entity/Entity")
            || internalName.equals("org/bukkit/entity/Player")
            || internalName.equals("org/bukkit/entity/LivingEntity")
            || internalName.equals("org/bukkit/util/Vector")
            || internalName.equals("java/lang/Integer")
            || internalName.equals("java/lang/Long")
            || internalName.equals("java/lang/Double")
            || internalName.equals("java/lang/Boolean");
    }
}
