package dev.releaselens.resilience;

public class CircuitOpenException extends RuntimeException {
    private final String circuitName;

    public CircuitOpenException(String circuitName) {
        super("Circuit breaker '" + circuitName + "' is OPEN; failing fast");
        this.circuitName = circuitName;
    }

    public String circuitName() {
        return circuitName;
    }
}
