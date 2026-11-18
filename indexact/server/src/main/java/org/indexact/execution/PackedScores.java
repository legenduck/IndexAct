package org.indexact.execution;

import java.util.*;

/** Exact binary64 values; constant/dictionary encoding never rounds a score. */
final class PackedScores {
    private static final Double ZERO=0.0;
    private final double[] palette;
    private final Object indexes;
    private PackedScores(double[] palette,Object indexes) {this.palette=palette;this.indexes=indexes;}
    static Object own(List<Double> input) {
        double[] raw=new double[input.size()]; boolean constant=true;
        for(int i=0;i<raw.length;i++) {
            raw[i]=input.get(i);
            if(i>0 && Double.doubleToRawLongBits(raw[i])!=Double.doubleToRawLongBits(raw[0]))constant=false;
        }
        if(raw.length==0)return raw;
        if(constant)return Double.doubleToRawLongBits(raw[0])==0?ZERO:Double.valueOf(raw[0]);
        if(raw.length<8)return raw;
        Map<Long,Integer> ids=new HashMap<>(); List<Double> values=new ArrayList<>(); int[] indices=new int[raw.length];
        for(int i=0;i<raw.length;i++) {
            long key=Double.doubleToRawLongBits(raw[i]);Integer index=ids.get(key);
            if(index==null) {index=values.size();ids.put(key,index);values.add(raw[i]);}
            indices[i]=index;
            // A dictionary cannot win once the palette alone occupies the raw vector's space.
            if(8L*values.size()+80>=8L*raw.length+16)return raw;
        }
        Object packed=PackedIntArray.own(indices);
        if(48L+8L*values.size()+PackedIntArray.heapEstimate(packed)>=16L+8L*raw.length)return raw;
        double[] palette=new double[values.size()];for(int i=0;i<palette.length;i++)palette[i]=values.get(i);
        return new PackedScores(palette,packed);
    }
    static double get(Object value,int index) {
        if(value instanceof double[] raw)return raw[index];
        if(value instanceof Double constant)return constant;
        PackedScores packed=(PackedScores)value;return packed.palette[PackedIntArray.get(packed.indexes,index)];
    }
    static long payload(Object value,Set<Object> seen) {
        if(!seen.add(value))return 0;
        if(value instanceof double[] raw)return 8L*raw.length;
        if(value instanceof Double)return 8;
        PackedScores packed=(PackedScores)value;
        return (seen.add(packed.palette)?8L*packed.palette.length:0)+PackedIntArray.payload(packed.indexes,seen);
    }
}
