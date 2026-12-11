package dev.weft.loader.mod;

import dev.weft.loader.WeftLog;
import net.fabricmc.loader.api.metadata.ModDependency.Kind;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Orders active mods so that each mod's {@code depends} (and installed {@code recommends}) come first.
 * Independent mods keep their discovery order. A dependency cycle is reported as a warning and its
 * members keep discovery order relative to each other.
 */
final class DependencyOrder {
    private DependencyOrder() {}

    static List<ModMetadata> sort(List<ModMetadata> mods, Map<String, ModResolver.Provider> providers) {
        var index = new HashMap<String, Integer>();
        for (int i = 0; i < mods.size(); i++) {
            index.put(mods.get(i).id(), i);
        }
        var dependents = new ArrayList<List<Integer>>();
        var dependencies = new ArrayList<List<Integer>>();
        int[] pending = new int[mods.size()];
        for (int i = 0; i < mods.size(); i++) {
            dependents.add(new ArrayList<>());
            dependencies.add(new ArrayList<>());
        }
        for (int i = 0; i < mods.size(); i++) {
            ModMetadata mod = mods.get(i);
            Set<String> before = new LinkedHashSet<>();
            for (ModRequirement requirement : mod.requirements()) {
                var provider = providers.get(requirement.id());
                if (provider != null && (requirement.kind() == Kind.DEPENDS
                        || requirement.kind() == Kind.RECOMMENDS && (mod.fabric() == null || requirement.matches(provider.version())))) {
                    before.add(provider.id());
                }
            }
            for (String dependency : before) {
                Integer target = index.get(dependency);
                if (target != null && target != i) {
                    dependents.get(target).add(i);
                    dependencies.get(i).add(target);
                    pending[i]++;
                }
            }
        }
        var ready = new PriorityQueue<Integer>();
        for (int i = 0; i < mods.size(); i++) {
            if (pending[i] == 0) {
                ready.add(i);
            }
        }
        var ordered = new ArrayList<ModMetadata>(mods.size());
        boolean[] placed = new boolean[mods.size()];
        while (ordered.size() < mods.size()) {
            if (ready.isEmpty()) {
                // Cycle: name only the mods in it, release its earliest member and keep going.
                List<Integer> cycle = findCycle(dependencies, placed);
                int first = cycle.stream().min(Integer::compare).orElseThrow();
                var names = new ArrayList<String>();
                for (int member : cycle) {
                    names.add(mods.get(member).id());
                }
                names.add(names.getFirst());
                WeftLog.warn("Dependency cycle " + String.join(" -> ", names) + "; initializing "
                        + mods.get(first).id() + " first");
                pending[first] = 0;
                ready.add(first);
            }
            int next = ready.poll();
            if (placed[next]) {
                continue;
            }
            placed[next] = true;
            ordered.add(mods.get(next));
            for (int dependent : dependents.get(next)) {
                if (!placed[dependent] && --pending[dependent] == 0) {
                    ready.add(dependent);
                }
            }
        }
        return List.copyOf(ordered);
    }

    /**
     * Every unplaced mod waits on another unplaced mod, so following those waits from any of them
     * must revisit a mod: the path from that mod's first visit is the cycle, in dependency order.
     */
    private static List<Integer> findCycle(List<List<Integer>> dependencies, boolean[] placed) {
        int start = 0;
        while (placed[start]) {
            start++;
        }
        var path = new ArrayList<Integer>();
        var position = new HashMap<Integer, Integer>();
        int current = start;
        while (!position.containsKey(current)) {
            position.put(current, path.size());
            path.add(current);
            int next = -1;
            for (int dependency : dependencies.get(current)) {
                // Discovery order breaks ties consistently, unlike the manifest maps' iteration order.
                if (!placed[dependency] && (next < 0 || dependency < next)) {
                    next = dependency;
                }
            }
            if (next < 0) {
                return List.of(current); // Not reachable while the queue is empty; fail safe.
            }
            current = next;
        }
        return List.copyOf(path.subList(position.get(current), path.size()));
    }

}
