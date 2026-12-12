package com.allocata.core.security;

import java.util.List;
import java.util.UUID;

import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.user.UserRole;

/**
 * Fills in {@link CurrentUser} controller parameters from the token that security has already
 * checked. It never looks at the request itself, so nothing the caller types can change who
 * they are. A token without a proper user id, tenant id and role is treated as not logged in.
 */
@Configuration
class CurrentUserResolver implements HandlerMethodArgumentResolver, WebMvcConfigurer {

	@Override
	public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
		resolvers.add(this);
	}

	@Override
	public boolean supportsParameter(MethodParameter parameter) {
		return parameter.getParameterType() == CurrentUser.class;
	}

	@Override
	public CurrentUser resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
			NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		if (!(authentication instanceof JwtAuthenticationToken token)) {
			throw new ApiException(ErrorCode.UNAUTHORIZED);
		}

		String userId = token.getToken().getSubject();
		String tenantId = token.getToken().getClaimAsString(TokenService.TENANT_CLAIM);
		String role = token.getToken().getClaimAsString(TokenService.ROLE_CLAIM);
		if (userId == null || tenantId == null || role == null) {
			throw new ApiException(ErrorCode.UNAUTHORIZED);
		}

		try {
			return new CurrentUser(UUID.fromString(userId), UUID.fromString(tenantId), UserRole.valueOf(role));
		}
		catch (IllegalArgumentException e) {
			throw new ApiException(ErrorCode.UNAUTHORIZED);
		}
	}

}
