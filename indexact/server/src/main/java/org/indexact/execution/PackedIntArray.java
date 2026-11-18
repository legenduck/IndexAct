package org.indexact.execution;

import java.util.Set;

/** Lossless selection between int32, bit packing and arithmetic runs, based only on storage size. */
final class PackedIntArray {
    private final long[] words;
    private final int size;
    private final int bits;
    private PackedIntArray(int[] values, int bits) {
        this.size=values.length; this.bits=bits;
        words=new long[Math.toIntExact(((long)size*bits+63)/64)];
        for(int i=0;i<size;i++) {
            long offset=(long)i*bits; int word=(int)(offset>>>6), shift=(int)(offset&63);
            if(bits==0) break;
            words[word]|=(long)values[i]<<shift;
            if(shift+bits>64) words[word+1]|=(long)values[i]>>>(64-shift);
        }
    }
    private int get(int index) {
        if(bits==0) return 0;
        long offset=(long)index*bits; int word=(int)(offset>>>6), shift=(int)(offset&63);
        long value=words[word]>>>shift;
        if(shift+bits>64) value|=words[word+1]<<(64-shift);
        return (int)(value&((1L<<bits)-1));
    }
    private static final class Runs {
        final int[] triples; // exclusive position end, first value, arithmetic step
        Runs(int[] values,int count) {
            triples=new int[count*3]; int out=0;
            for(int start=0;start<values.length;) {
                int end=start+1, step=end<values.length?values[end]-values[start]:0;
                while(end<values.length && (long)values[end-1]+step==values[end]) end++;
                triples[out++]=end; triples[out++]=values[start]; triples[out++]=step; start=end;
            }
        }
        int get(int index) {
            int low=0,high=triples.length/3;
            while(low<high) {int mid=(low+high)>>>1;if(index<triples[mid*3])high=mid;else low=mid+1;}
            int start=low==0?0:triples[(low-1)*3];
            return (int)((long)triples[low*3+1]+(long)(index-start)*triples[low*3+2]);
        }
    }
    static Object own(int[] values) {
        int max=0,runs=0;
        for(int value:values) {if(value<0)throw new IllegalArgumentException("negative packed integer");max=Math.max(max,value);}
        for(int start=0;start<values.length;runs++) {
            int end=start+1,step=end<values.length?values[end]-values[start]:0;
            while(end<values.length && (long)values[end-1]+step==values[end])end++;
            start=end;
        }
        int bits=32-Integer.numberOfLeadingZeros(max);
        long raw=16L+4L*values.length,packed=48L+8L*(((long)values.length*bits+63)/64),run=40L+12L*runs;
        if(run<raw && run<packed)return new Runs(values,runs);
        return packed<raw?new PackedIntArray(values,bits):values;
    }
    static int size(Object value) {
        if(value instanceof int[] array)return array.length;
        if(value instanceof PackedIntArray packed)return packed.size;
        int[] triples=((Runs)value).triples;return triples.length==0?0:triples[triples.length-3];
    }
    static int get(Object value,int index) {
        if(value instanceof int[] array)return array[index];
        if(value instanceof PackedIntArray packed)return packed.get(index);
        return ((Runs)value).get(index);
    }
    static int[] copy(Object value) {
        int[] result=new int[size(value)];for(int i=0;i<result.length;i++)result[i]=get(value,i);return result;
    }
    static long heapEstimate(Object value) {
        if(value instanceof int[] array)return 16L+4L*array.length;
        if(value instanceof PackedIntArray packed)return 48L+8L*packed.words.length;
        return 40L+4L*((Runs)value).triples.length;
    }
    static long payload(Object value,Set<Object> seen) {
        if(!seen.add(value))return 0;
        if(value instanceof int[] array)return 4L*array.length;
        if(value instanceof PackedIntArray packed)return seen.add(packed.words)?8L*packed.words.length:0;
        int[] triples=((Runs)value).triples;return seen.add(triples)?4L*triples.length:0;
    }
}
