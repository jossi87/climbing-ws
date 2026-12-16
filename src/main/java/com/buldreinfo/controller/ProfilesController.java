package com.buldreinfo.controller;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.buldreinfo.config.OpenApiConfig;
import com.buldreinfo.dao.MediaRepository;
import com.buldreinfo.dao.UserRepository;
import com.buldreinfo.exception.InternalServerErrorException;
import com.buldreinfo.exception.ValidationFailedException;
import com.buldreinfo.infrastructure.RequestContext;
import com.buldreinfo.model.Media;
import com.buldreinfo.model.Profile;
import com.buldreinfo.model.Profile.ProfileIdentity;
import com.buldreinfo.model.ProfileAscent;
import com.buldreinfo.model.ProfileTodo;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

@Tag(name = "Profiles")
@RestController
@RequestMapping("/profiles")
public class ProfilesController {
	/** Upper bound for the fan-out below: a request must fail instead of hanging forever when a query gets stuck. */
	private static final long FANOUT_TIMEOUT_SECONDS = 30;

	private final RequestContext requestContext;
	private final MediaRepository mediaRepo;
	private final UserRepository userRepo;

	public ProfilesController(RequestContext requestContext, MediaRepository mediaRepo, UserRepository userRepo) {
		this.requestContext = requestContext;
		this.mediaRepo = mediaRepo;
		this.userRepo = userRepo;
	}

	@Operation(summary = "Get profile by id")
	@GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
	public ResponseEntity<Profile> getProfiles(HttpServletRequest request, 
			@RequestParam(name = "id") int reqUserId) {
		if (reqUserId <= 0) throw new ValidationFailedException("Invalid user id=" + reqUserId);
		userRepo.ensureUserExists(reqUserId);
		var setup = requestContext.getSetup(request);
		// Resolved on the request thread: the security context and the request parameters are thread-bound, the three
		// queries below run on own virtual threads. supplyAsync() without an executor runs on ForkJoinPool.commonPool(),
		// whose few workers are shared with the pdf/image jobs: when they are stuck, join() parks the Tomcat thread
		// forever. Meta, AreaService and SectorService fan out the same way.
		var authUserId = requestContext.getAuthenticatedUserId();
		var idLanguage = requestContext.getLanguageId(request);
		var executor = Executors.newVirtualThreadPerTaskExecutor();
		try {
			var identityFuture = CompletableFuture.supplyAsync(() -> userRepo.getProfileIdentity(setup, reqUserId), executor);
			var kpisFuture = CompletableFuture.supplyAsync(() -> userRepo.getProfileKpis(reqUserId), executor);
			var disciplinesFuture = CompletableFuture.supplyAsync(() -> userRepo.getProfileDisciplines(authUserId, setup, reqUserId, idLanguage), executor);
			awaitAll(CompletableFuture.allOf(identityFuture, kpisFuture, disciplinesFuture));
			return ResponseEntity.ok(new Profile(identityFuture.join(), kpisFuture.join(), disciplinesFuture.join()));
		} finally {
			// Nothing is left running on the happy path; on a timeout this abandons the stuck tasks so the
			// request thread is released instead of waiting for them.
			executor.shutdownNow();
		}
	}

	private static void awaitAll(CompletableFuture<?> fanout) {
		try {
			fanout.get(FANOUT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		} catch (TimeoutException e) {
			throw new InternalServerErrorException("Loading profile timed out after " + FANOUT_TIMEOUT_SECONDS + "s", e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new InternalServerErrorException("Interrupted while loading profile", e);
		} catch (ExecutionException e) {
			throw new InternalServerErrorException("Failed to load profile", e.getCause() != null ? e.getCause() : e);
		}
	}

	@Operation(summary = "Get profile ascents")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	@GetMapping(value = "/ascents", produces = MediaType.APPLICATION_JSON_VALUE)
	public ResponseEntity<List<ProfileAscent>> getProfilesAscents(HttpServletRequest request, @RequestParam(name = "id") int id) {
		if (id <= 0) throw new ValidationFailedException("Invalid user id=" + id);
		userRepo.ensureUserExists(id);
		var authUserId = requestContext.getAuthenticatedUserId();
		return ResponseEntity.ok(userRepo.getProfileAscents(authUserId, id, requestContext.getLanguageId(request)));
	}

	@Operation(summary = "Get profile media by user id")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	@GetMapping(value = "/media", produces = MediaType.APPLICATION_JSON_VALUE)
	public ResponseEntity<List<Media>> getProfilesMedia(HttpServletRequest request, @RequestParam(name = "id") int id,
			@RequestParam(name = "captured", defaultValue = "false") boolean captured) {
		if (id <= 0) throw new ValidationFailedException("Invalid user id=" + id);
		userRepo.ensureUserExists(id);
		var authUserId = requestContext.getAuthenticatedUserId();
		return ResponseEntity.ok(mediaRepo.getProfileMedia(authUserId, id, captured, requestContext.getLanguageId(request)));
	}

	@Operation(summary = "Get profile todo")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	@GetMapping(value = "/todo", produces = MediaType.APPLICATION_JSON_VALUE)
	public ResponseEntity<ProfileTodo> getProfilesTodo(HttpServletRequest request, @RequestParam(name = "id") int id) {
		if (id <= 0) throw new ValidationFailedException("Invalid user id=" + id);
		userRepo.ensureUserExists(id);
		var authUserId = requestContext.getAuthenticatedUserId();
		return ResponseEntity.ok(userRepo.getProfileTodo(authUserId, id, requestContext.getLanguageId(request)));
	}

	@Operation(summary = "Update profile identity")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	@PostMapping(value = "/identity")
	public ResponseEntity<Void> postProfilesIdentity(@RequestBody ProfileIdentity profile) {
		if (profile == null) throw new ValidationFailedException("Profile identity payload is missing");
		var authUserId = requestContext.getAuthenticatedUserId();
		userRepo.setProfile(authUserId, profile);
		return ResponseEntity.ok().build();
	}

	@Operation(summary = "Update theme preference (light/dark)")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	@PostMapping(value = "/theme")
	public ResponseEntity<Void> postProfilesTheme(@RequestParam(name = "themePreference") String themePreference) {
		if (themePreference == null || (!themePreference.equals("light") && !themePreference.equals("dark"))) {
			throw new ValidationFailedException("Invalid theme preference. Must be 'light' or 'dark'.");
		}
		var authUserId = requestContext.getAuthenticatedUserId();
		userRepo.setThemePreference(authUserId, themePreference);
		return ResponseEntity.ok().build();
	}

	@Operation(summary = "Update language preference")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	@PostMapping(value = "/language")
	public ResponseEntity<Void> postProfilesLanguage(@RequestParam(name = "languagePreference") String languagePreference) {
		if (languagePreference == null || languagePreference.isBlank()) {
			throw new ValidationFailedException("Invalid language preference. Must be a supported language code.");
		}
		var authUserId = requestContext.getAuthenticatedUserId();
		userRepo.setLanguagePreference(authUserId, languagePreference);
		return ResponseEntity.ok().build();
	}
}
