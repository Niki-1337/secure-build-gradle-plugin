package example;

import java.time.Instant;

public final class App {
    private App() {
    }

    public static void main(String[] args) {
        System.out.println(greeting("developer"));
    }

    public static String greeting(String name) {
        return "Hello, " + name + ". Build time: " + Instant.EPOCH;
    }
}
