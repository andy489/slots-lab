package com.slotslab.simulation.config;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class SymbolTable {

    private final Map<Integer, SymbolConfig> byId;
    private final int wildId;
    private final Set<Integer> wildIds;

    public SymbolTable(List<SymbolConfig> configs) {
        byId = new HashMap<>(configs.size() * 2);
        int foundWild = -1;
        wildIds = new HashSet<>();
        for (SymbolConfig cfg : configs) {
            byId.put(cfg.symbolId(), cfg);
            if (cfg.type() == SymbolType.WILD) {
                wildIds.add(cfg.symbolId());
                foundWild = cfg.symbolId();
            }
        }
        wildId = foundWild;
    }

    public SymbolConfig get(int id)  { return byId.get(id); }
    public boolean isWild(int id)    { return wildIds.contains(id); }
    public boolean isScatter(int id) {
        SymbolConfig c = byId.get(id);
        return c != null && c.type() == SymbolType.SCATTER;
    }
    public int wildId() { return wildId; }
    public Collection<SymbolConfig> all() { return byId.values(); }
}
