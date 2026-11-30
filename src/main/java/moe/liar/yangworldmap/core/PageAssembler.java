package moe.liar.yangworldmap.core;

import java.util.*;

/** Connection-scoped, bounded page assembly. A partial snapshot never replaces visible data. */
public final class PageAssembler<T> {
    private final int maximumPages, maximumItems;
    private long sequence;
    private int count, size;
    private boolean hasSequence, complete;
    private final Map<Integer,List<T>> pages=new HashMap<>();
    public PageAssembler(int maximumPages,int maximumItems){if(maximumPages<1||maximumItems<1)throw new IllegalArgumentException();this.maximumPages=maximumPages;this.maximumItems=maximumItems;}
    public Optional<List<T>> accept(long sequence,int index,int count,List<T> items){
        if(count<1||count>maximumPages||index<0||index>=count||items==null||items.size()>maximumItems||items.stream().anyMatch(Objects::isNull))throw new IllegalArgumentException("Invalid snapshot page");
        if(hasSequence && (sequence<this.sequence||sequence==this.sequence&&complete))return Optional.empty();
        if(!hasSequence || sequence>this.sequence){this.sequence=sequence;this.hasSequence=true;this.count=count;size=0;complete=false;pages.clear();}
        if(count!=this.count)throw new IllegalArgumentException("Inconsistent snapshot page count");
        List<T> copy=List.copyOf(items),old=pages.get(index);long next=(long)size-(old==null?0:old.size())+copy.size();
        if(next>maximumItems)throw new IllegalArgumentException("Snapshot item limit exceeded");
        pages.put(index,copy);size=(int)next;
        if(pages.size()!=count)return Optional.empty();
        List<T> result=new ArrayList<>(size);for(int n=0;n<count;n++)result.addAll(pages.get(n));
        complete=true;pages.clear();return Optional.of(List.copyOf(result));
    }
    public void clear(){pages.clear();sequence=0;hasSequence=false;count=size=0;complete=false;}
}
