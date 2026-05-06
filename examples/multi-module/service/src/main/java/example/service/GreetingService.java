package example.service;

import example.api.Greeting;

public final class GreetingService {
    public Greeting createGreeting(String name) {
        return new Greeting("Hello, " + name);
    }
}
