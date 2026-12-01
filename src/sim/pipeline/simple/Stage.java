package sim.pipeline.simple;

import sim.pipeline.windUpKeyToy.WindUpStage;

public class Stage<T extends Integer> {
    T t;
    private Stage<T> p;
    private Stage<T> n;

    public Stage() {
        this.t = (T) Integer.valueOf(0);
        this.p = null;
        this.n = null;
    }

    public static <T extends Integer> Stage<T> create() {
        return new Stage<>();
    }

    public Stage<T> key(T t){
        Stage<T> s = new Stage<>();
        s.t = t;
        s.p = this;
        this.n = s;
        return s;
    }

    private T process(T energy) {
        System.out.println("Key stage processing -> energy available: " + energy + ", energy required: " + this.t);
        return (T) Integer.valueOf(energy.intValue() - this.t.intValue());
    }

    public void release(){
        T energyStored = (T) Integer.valueOf(0);
        Stage<T> curr = this;
        while (curr != null && curr.p != null) {
            energyStored = (T) Integer.valueOf(energyStored.intValue() + curr.t.intValue());
            curr = curr.p;
        }

        System.out.println("Total stored energy: " + energyStored);
        Stage<T> head = curr;
        while(head != null) {
            energyStored = head.process(energyStored);
            head = head.n;

        }
        System.out.println("Final energy after release completed: " + energyStored);
    }

}
