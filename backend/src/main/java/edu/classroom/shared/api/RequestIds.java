package edu.classroom.shared.api;
import java.util.UUID;
import org.slf4j.MDC;
public final class RequestIds {
    private RequestIds() {}
    public static String current() { String id=MDC.get("requestId"); return id==null?UUID.randomUUID().toString():id; }
}
