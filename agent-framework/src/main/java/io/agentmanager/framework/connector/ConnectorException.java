package io.agentmanager.framework.connector;

public class ConnectorException extends RuntimeException {

    private final String code;

    public ConnectorException(String code, String detail) {
        super(code + ": " + detail);
        this.code = code;
    }

    public ConnectorException(String code, String detail, Throwable cause) {
        super(code + ": " + detail, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }

    public String errorMessage() {
        return getMessage();
    }
}
