package edu.classroom.identity;
import edu.classroom.shared.api.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
@Component
public class CurrentUser {
    public SessionUser require() {
        var authentication=SecurityContextHolder.getContext().getAuthentication();
        if(authentication==null || !(authentication.getPrincipal() instanceof SessionUser user)) throw new BusinessException(ErrorCode.AUTH_REQUIRED);
        return user;
    }
    public SessionUser teacher() {
        var user=require(); if(!user.role().equals("TEACHER")) throw new BusinessException(ErrorCode.FORBIDDEN); return user;
    }
    public SessionUser student() {
        var user=require(); if(!user.role().equals("STUDENT")) throw new BusinessException(ErrorCode.FORBIDDEN); return user;
    }
}
