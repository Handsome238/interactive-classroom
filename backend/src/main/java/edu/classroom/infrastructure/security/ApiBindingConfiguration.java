package edu.classroom.infrastructure.security;

import java.util.UUID;
import java.beans.PropertyEditorSupport;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.InitBinder;

@ControllerAdvice
public class ApiBindingConfiguration {
    @InitBinder
    public void bindUuid(WebDataBinder binder) {
        // 自定义 editor 优先于 Spring 默认 UUIDEditor，避免转换失败后退回宽松的 UUID.fromString。
        binder.registerCustomEditor(UUID.class, new PropertyEditorSupport() {
            @Override public void setAsText(String value) {
                if (!value.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
                    throw new IllegalArgumentException("UUID must use the full 36-character format");
                }
                setValue(UUID.fromString(value));
            }
        });
    }
}
