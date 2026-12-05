package com.slotslab.reel;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public record SymbolStack(
        @JsonProperty("symbolIds")    List<Integer> symbolIds,
        @JsonProperty("stackSizes")   List<Integer> stackSizes,
        @JsonProperty("stackChances") List<Double>  stackChances,
        @JsonProperty("minDistance")  Integer       minDistance
) {}
