package org.egov.Utils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.zuul.context.RequestContext;
import lombok.extern.slf4j.Slf4j;
import org.egov.model.EventLogRequest;
import org.egov.model.RequestCaptureCriteria;
import org.egov.producer.Producer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
@Slf4j
public class EventLoggerUtil {
    @Autowired
    Producer producer;

    @Value("${eventlog.captureInputBody:false}")
    private boolean captureInputBody;

    @Value("${eventlog.captureOutputBody:false}")
    private boolean captureOutputBody;

    @Value("${eventlog.captureOutputBodyOnlyOnError:true}")
    private boolean captureOutputBodyOnlyOnError;

    private RequestCaptureCriteria criteria;

    @PostConstruct
    public void init(){
        criteria = RequestCaptureCriteria.builder()
            .captureInputBody(captureInputBody)
            .captureOutputBody(captureOutputBody)
            .captureOutputBodyOnlyForError(captureOutputBodyOnlyOnError)
            .build();
    }

    public Object logCurrentRequest(String topic){
        try {
            EventLogRequest request = EventLogRequest.fromRequestContext(RequestContext.getCurrentContext(), criteria);
            producer.push(topic, request);
        } catch (Exception ex) {
            log.error("event logger", ex);
        }
        return null;
    }

    public void logLoginAudit() {
        try {
            EventLogRequest request = EventLogRequest.fromRequestContext(RequestContext.getCurrentContext(),
                RequestCaptureCriteria.builder().build());
            Map<String, Object> audit = new LinkedHashMap<>();
            audit.put("timestamp", request.getTimestamp());
            audit.put("method", request.getMethod());
            audit.put("url", request.getUrl());
            audit.put("statusCode", request.getStatusCode());
            audit.put("loginUser", request.getLoginUser());
            audit.put("clientIp", request.getClientIp());
            if (request.getGrantType().isEmpty()) {
                audit.put("eventType", "OTP_REQUEST");
            } else {
                boolean completed = request.getStatusCode() >= 200 && request.getStatusCode() < 300;
                audit.put("eventType", completed ? "LOGIN_COMPLETED" : "LOGIN_FAILED");
                audit.put("grantType", request.getGrantType());
                audit.put("userType", request.getUserType());
                audit.put("tenantId", request.getTenantId());
            }
            log.info("LOGIN_AUDIT {}", new ObjectMapper().writeValueAsString(audit));
        } catch (Exception exception) {
            log.warn("Unable to write login audit record");
        }
    }
}
