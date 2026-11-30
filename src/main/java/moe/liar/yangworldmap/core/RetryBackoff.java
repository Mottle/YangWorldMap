package moe.liar.yangworldmap.core;

import java.util.LinkedHashMap;

/** Bounded, caller-clocked retry state; a changed content key gets a fresh attempt. */
public final class RetryBackoff<K> {
    private record Failure(int attempts,long retryAt) {}
    private final LinkedHashMap<K,Failure> failures=new LinkedHashMap<>();
    private final int capacity;private final long initial,maximum;
    public RetryBackoff(int capacity,long initial,long maximum){if(capacity<1||initial<1||maximum<initial)throw new IllegalArgumentException();this.capacity=capacity;this.initial=initial;this.maximum=maximum;}
    public boolean ready(K key,long now){var failure=failures.get(key);return failure==null||now-failure.retryAt()>=0;}
    public void failed(K key,long now){var previous=failures.remove(key);int attempts=previous==null?1:Math.min(30,previous.attempts()+1);long delay=initial;for(int n=1;n<attempts&&delay<maximum;n++)delay=Math.min(maximum,delay>maximum/2?maximum:delay*2);failures.put(key,new Failure(attempts,now+delay));while(failures.size()>capacity)failures.remove(failures.keySet().iterator().next());}
    public void succeeded(K key){failures.remove(key);}
    public void clear(){failures.clear();}
}
