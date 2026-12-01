package sim.pipeline.simple;

public class StageDemo {
    public static void main(String[] args) {
        Stage.create()
                .key(1)
                .key(3)
                .key(1)
                .key(2)
                .release();
    }
}
