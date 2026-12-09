package org.egov.Utils;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.zuul.context.RequestContext;
import com.netflix.zuul.exception.ZuulException;
import org.apache.commons.io.IOUtils;
import org.egov.exceptions.CustomException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.netflix.zuul.util.ZuulRuntimeException;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;

public class ExceptionUtils {
    private static final Logger logger = LoggerFactory.getLogger(ExceptionUtils.class);
    private static final String SEND_ERROR_FILTER_RAN = "sendErrorFilter.ran";
    private static final String INVALID_ACCESS_TOKEN_EXCEPTION = "InvalidAccessTokenException";
    private static final String INVALID_ACCESS_TOKEN_DESCRIPTION =
        "The access token is invalid or has expired. Please log in again.";

    private static String getObjectJSONString(Object obj) throws JsonProcessingException {
        return new ObjectMapper().writeValueAsString(obj);
    }

    private static HashMap<String, Object> getErrorInfoObject(String code, String message, String description) {
        String errorTemplate = "{\n" +
            "    \"ResponseInfo\": null,\n" +
            "    \"Errors\": [\n" +
            "        {\n" +
            "            \"code\": \"Exception\",\n" +
            "            \"message\": null,\n" +
            "            \"description\": null,\n" +
            "            \"params\": null\n" +
            "        }\n" +
            "    ]\n" +
            "}";
        ObjectMapper objectMapper = new ObjectMapper();
        try {
            HashMap<String, Object> errorInfo = objectMapper.readValue(errorTemplate, new TypeReference<HashMap<String, Object>>() {
            });
            HashMap<String, Object> error = (HashMap<String, Object>) ((List<Object>) errorInfo.get("Errors")).get(0);
            error.put("code", code);
            error.put("message", message);
            error.put("description", description);
            return errorInfo;
        } catch (IOException e) {
            logger.error("IO Exception while getting errorInfo object: " + e.getMessage());
        }

        return null;
    }

    public static void setCustomException(HttpStatus status, String message)  {
        try {
            _setExceptionBody(status, getErrorInfoObject("CustomException", message, message));
        } catch (JsonProcessingException e) {
            e.printStackTrace();
        }
    }

    private static void _setExceptionBody(HttpStatus status, Object body) throws JsonProcessingException {
        if (status.is5xxServerError()) {
            String code = "INTERNAL_SERVER_ERROR";
            String message = "Something went wrong. Please try again later.";
            if (status == HttpStatus.GATEWAY_TIMEOUT) {
                code = "GATEWAY_TIMEOUT";
                message = "The request timed out. Please try again.";
            } else if (status == HttpStatus.BAD_GATEWAY || status == HttpStatus.SERVICE_UNAVAILABLE) {
                code = "SERVICE_UNAVAILABLE";
                message = "The service is temporarily unavailable. Please try again later.";
            }
            body = getErrorInfoObject(code, message, null);
        }
        _setExceptionBody(status, getObjectJSONString(body));
    }

    private static void _setExceptionBody(HttpStatus status, String body) {
        RequestContext ctx = RequestContext.getCurrentContext();

        ctx.setSendZuulResponse(false);
        ctx.setResponseStatusCode(status.value());
        ctx.getResponse().setContentType("application/json");
        IOUtils.closeQuietly(ctx.getResponseDataStream());
        ctx.setResponseDataStream(null);
        ctx.setResponseGZipped(false);
        ctx.getZuulResponseHeaders().removeIf(header -> "Content-Encoding".equalsIgnoreCase(header.first())
            || "Content-Length".equalsIgnoreCase(header.first()));
        if (body == null)
            body = "{}";
        ctx.setResponseBody(body);
        ctx.remove("error.status_code");
        ctx.set(SEND_ERROR_FILTER_RAN);
        ctx.remove("throwable");
    }

    public static void RaiseException(Throwable ex) {
        throw new RuntimeException(ex);
    }

    public static void raiseCustomException(HttpStatus status, String message) {
        throw new RuntimeException(new CustomException(message, status.value(), "CustomException"));
    }

    public static void raiseErrorFilterException( RequestContext ctx) {
//        RequestContext ctx = RequestContext.getCurrentContext();
        Throwable e = ctx.getThrowable() == null ? (Throwable)ctx.get("error.exception") : ctx.getThrowable();

        try {
            if (e == null) {
                if (ctx.getResponseStatusCode() >= 500) {
                    HttpStatus status = HttpStatus.resolve(ctx.getResponseStatusCode());
                    _setExceptionBody(status == null ? HttpStatus.INTERNAL_SERVER_ERROR : status, (Object) null);
                } else if (ctx.getResponseStatusCode() == HttpStatus.NOT_FOUND.value()) {
                    _setExceptionBody(HttpStatus.NOT_FOUND, getErrorInfoObject("ResourceNotFoundException",
                        "The resource - " + ctx.getRequest().getRequestURI() + " not found", null));
                } else if (ctx.getResponseStatusCode() == HttpStatus.BAD_REQUEST.value()) {
                    String existingResponse = Utils.getResponseBody(ctx);

                    if (existingResponse != null && existingResponse.contains("InvalidAccessTokenException"))
                        _setExceptionBody(HttpStatus.UNAUTHORIZED, existingResponse);
                }
                return;
            }

            HttpStatus errorStatus = HttpStatus.INTERNAL_SERVER_ERROR;
            while (e instanceof ZuulException || e instanceof ZuulRuntimeException || e.getClass().equals(RuntimeException.class)) {
                if (e instanceof ZuulException) {
                    HttpStatus status = HttpStatus.resolve(((ZuulException) e).nStatusCode);
                    if (status != null && status.is5xxServerError()) {
                        errorStatus = status;
                    }
                }
                if (e.getCause() == null) {
                    break;
                }
                e = e.getCause();
            }

            logger.error("Gateway request failed", e);

            String exceptionName = e.getClass().getSimpleName();
            String exceptionMessage = ((Throwable) e).getMessage();

            if (exceptionName.equalsIgnoreCase("HttpHostConnectException") ||
                exceptionName.equalsIgnoreCase("ResourceAccessException")) {
                _setExceptionBody(errorStatus == HttpStatus.GATEWAY_TIMEOUT ? errorStatus : HttpStatus.BAD_GATEWAY,
                    (Object) null);
            } else if (exceptionName.equalsIgnoreCase("NullPointerException")) {
                _setExceptionBody(HttpStatus.INTERNAL_SERVER_ERROR, getErrorInfoObject(exceptionName, exceptionMessage, exceptionMessage));
            } else if (exceptionName.equalsIgnoreCase("HttpClientErrorException")) {
                String existingResponse = ((HttpClientErrorException) e).getResponseBodyAsString();
                if (existingResponse.contains("InvalidAccessTokenException"))
                    _setExceptionBody(HttpStatus.UNAUTHORIZED, existingResponse);
                else
                    _setExceptionBody(((HttpClientErrorException) e).getStatusCode(), existingResponse);
            } else if (isInvalidAccessTokenError(e)) {
                // The UIs log the user out only when an error names InvalidAccessTokenException in its message, so
                // that is stated explicitly instead of relying on egov-user's body, which carries it only as the code.
                _setExceptionBody(HttpStatus.UNAUTHORIZED, getErrorInfoObject(INVALID_ACCESS_TOKEN_EXCEPTION,
                    INVALID_ACCESS_TOKEN_EXCEPTION, INVALID_ACCESS_TOKEN_DESCRIPTION));
            } else if (exceptionName.equalsIgnoreCase("InvalidAccessTokenException")) {
                _setExceptionBody(HttpStatus.UNAUTHORIZED, getErrorInfoObject(exceptionName, exceptionMessage, exceptionMessage));
            } else if (exceptionName.equalsIgnoreCase("RateLimitExceededException")) {
                _setExceptionBody(HttpStatus.TOO_MANY_REQUESTS, getErrorInfoObject(exceptionName, "Rate limit exceeded", null));
            }else if (exceptionName.equalsIgnoreCase("JsonParseException")) {
                _setExceptionBody(HttpStatus.BAD_REQUEST, getErrorInfoObject(exceptionName, "Bad request", null));
            }else if (exceptionName.equalsIgnoreCase("CustomException")) {
                CustomException ce = (CustomException)e;
                _setExceptionBody(HttpStatus.valueOf(ce.nStatusCode), getErrorInfoObject(exceptionName, exceptionMessage, exceptionMessage));
            } else {
                _setExceptionBody(errorStatus, (Object) null);
            }
        } catch (Exception e1) {
            logger.error("Exception while raising error filter exception: " + e1.getMessage());
        }
    }

    /**
     * RestTemplate throws status-specific subclasses (e.g. {@code HttpClientErrorException.BadRequest} for egov-user's
     * 400 on a revoked token), whose simple names never match the name-based HttpClientErrorException branch.
     */
    private static boolean isInvalidAccessTokenError(Throwable e) {
        return e instanceof HttpClientErrorException
            && ((HttpClientErrorException) e).getResponseBodyAsString().contains(INVALID_ACCESS_TOKEN_EXCEPTION);
    }
}
