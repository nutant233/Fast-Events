package io.github.nutant.fastevents;

import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class FastEventsPlugin implements ILaunchPluginService {

    private static final Logger LOGGER = LogManager.getLogger("FastEvents");

    /** Mixin targets we already reported, so the skip log stays a single line per class. */
    private static final Set<String> SKIPPED_MIXIN_TARGETS = ConcurrentHashMap.newKeySet();

    static {
        // Register with Mixin as early as possible: a Mixin-target class processed before this mod's first
        // launch-plugin callback would otherwise miss the post-Mixin rewrite.
        MixinPostRewrite.register();
    }

    private static final EnumSet<Phase> HANDLE = EnumSet.of(Phase.AFTER);
    private static final EnumSet<Phase> SKIP = EnumSet.noneOf(Phase.class);

    /** Internal-name prefixes that are left alone, from {@code -Dfastevents.exclude=a.b,c.d}. */
    private static final String[] EXCLUDED = excluded();

    private static String[] excluded() {
        final String property = System.getProperty("fastevents.exclude", "").trim();
        if (property.isEmpty()) {
            return new String[0];
        }
        final List<String> prefixes = new ArrayList<>();
        for (final String raw : property.split(",")) {
            final String prefix = raw.trim().replace('.', '/');
            if (!prefix.isEmpty()) {
                prefixes.add(prefix);
            }
        }
        final String[] result = prefixes.toArray(new String[0]);
        LOGGER.info("[FastEvents] not touching classes under {}", String.join(", ", result));
        return result;
    }

    private static boolean isExcluded(final String internalName) {
        for (final String prefix : EXCLUDED) {
            if (internalName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String name() {
        return "fastevents";
    }

    @Override
    public EnumSet<Phase> handlesClass(final Type classType, final boolean isEmpty) {
        if (isEmpty) return SKIP;
        final String internalName = classType.getInternalName();
        if (internalName.indexOf('/') < 0) return SKIP;
        if (EXCLUDED.length > 0 && isExcluded(internalName)) return SKIP;
        return HANDLE;
    }

    @Override
    public int processClassWithFlags(final Phase phase, final ClassNode classNode, final Type classType, final String reason) {
        MixinPostRewrite.register();
        if (MixinAware.isTarget(classNode.name)) {
            if (SKIPPED_MIXIN_TARGETS.add(classNode.name)) {
                LOGGER.info("[FastEvents] not rewriting {} in the launch phase (Mixin target; rewritten after Mixin)", classNode.name);
            }
            return ComputeFlags.NO_REWRITE;
        }
        if (!PostCallRewriter.referencesBus(classNode)) return ComputeFlags.NO_REWRITE;
        final PostCallRewriter rewriter = new PostCallRewriter();
        final int changed = rewriter.rewrite(classNode);
        if (changed <= 0) return ComputeFlags.NO_REWRITE;
        return rewriter.guardSites > 0 ? ComputeFlags.COMPUTE_FRAMES : ComputeFlags.COMPUTE_MAXS;
    }
}
