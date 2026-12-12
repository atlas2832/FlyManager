package io.github.atlas2832.flymanager.transformer;

import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import cpw.mods.modlauncher.api.ITransformerActivity;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumSet;

public class FlyLaunchPlugin implements ILaunchPluginService {
    private static final Logger LOGGER = LoggerFactory.getLogger("FlyManagerPlugin");

    // Registered once via reflection from FlyMixinPlugin (mixin loads before mod classes).
    public FlyLaunchPlugin() {
    }

    @Override
    public String name() {
        return "flymanager_plugin";
    }

    @Override
    public int processClassWithFlags(Phase phase, ClassNode classNode, Type classType, String reason) {
        if (classNode.name.startsWith("io/github/atlas2832/flymanager/"))
            return ComputeFlags.NO_REWRITE;
        if (!reason.equals(ITransformerActivity.CLASSLOADING_REASON))
            return ComputeFlags.NO_REWRITE;

        return transformClass(classNode);
    }

    @Override
    public EnumSet<Phase> handlesClass(Type type, boolean b) {
        // getClassName() returns dotted names.
        // Every class is scanned: ability writes live in arbitrary caller classes,
        // including Mixin-injected methods on vanilla Player/LocalPlayer.
        String name = type.getClassName();
        if (name.startsWith("io.github.atlas2832.flymanager.")) {
            return EnumSet.noneOf(Phase.class);
        }
        return EnumSet.of(Phase.AFTER, Phase.BEFORE);
    }

    private static final String MAYFLY_SRG = "f_35936_";
    private static final String MAYFLY_MCP = "mayfly";
    private static final String FLYING_SRG = "f_35935_";
    private static final String FLYING_MCP = "flying";

    private static final String ABILITIES = "net/minecraft/world/entity/player/Abilities";
    private static final String FLY_MANAGER = "io/github/atlas2832/flymanager/FlyManager";

    // SRG method names do not exist in the test environment's mapping files,
    // so the known callers are shown with their deobfuscated names in logs.
    private static final java.util.Map<String, String> METHOD_DISPLAY = java.util.Map.of(
        "m_5767_", "handlePlayerAbilities",
        "m_6828_", "handlePlayerAbilities",
        "m_8107_", "tick",
        "m_35950_", "load",
        "m_46398_", "updatePlayerAbilities");

    private static String displayMethodName(String name) {
        return METHOD_DISPLAY.getOrDefault(name, name);
    }

    // Replacements keep the exact same stack shape and instruction size
    // ([receiver, args] -> [args, receiver]), so frames and maxs stay valid.
    private int transformClass(ClassNode classNode) {
        boolean modified = false;
        for (MethodNode method : classNode.methods) {
            if (transformMethod(method, classNode.name)) {
                modified = true;
            }
        }
        return modified ? ComputeFlags.SIMPLE_REWRITE : ComputeFlags.NO_REWRITE;
    }

    private boolean transformMethod(MethodNode method, String className) {
        boolean modified = false;
        for (AbstractInsnNode insn : method.instructions.toArray()) {
            if (insn.getOpcode() == Opcodes.PUTFIELD
                && transformAbilityWrite(method, className, (FieldInsnNode) insn)) {
                modified = true;
            }
        }
        return modified;
    }

    private boolean transformAbilityWrite(MethodNode method, String className, FieldInsnNode f) {
        if (!ABILITIES.equals(f.owner) || !"Z".equals(f.desc)) {
            return false;
        }
        String hook;
        String field;
        if (MAYFLY_MCP.equals(f.name) || MAYFLY_SRG.equals(f.name)) {
            hook = "setRequested";
            field = "mayfly";
        } else if (FLYING_MCP.equals(f.name) || FLYING_SRG.equals(f.name)) {
            hook = "setFlying";
            field = "flying";
        } else {
            return false;
        }
        LOGGER.info("REPLACED {} write in {}.{}{}",
            field, className, displayMethodName(method.name), method.desc);
        InsnList replacement = new InsnList();
        replacement.add(new MethodInsnNode(
            Opcodes.INVOKESTATIC,
            FLY_MANAGER,
            hook,
            "(L" + ABILITIES + ";Z)V",
            false));
        method.instructions.insertBefore(f, replacement);
        method.instructions.remove(f);
        return true;
    }
}
