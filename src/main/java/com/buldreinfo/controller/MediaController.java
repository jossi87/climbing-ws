package com.buldreinfo.controller;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandles;
import java.net.URI;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.buldreinfo.beans.S3KeyGenerator;
import com.buldreinfo.beans.StorageType;
import com.buldreinfo.config.AsyncConfig;
import com.buldreinfo.config.OpenApiConfig;
import com.buldreinfo.dao.RegionRepository;
import com.buldreinfo.exception.ForbiddenException;
import com.buldreinfo.exception.InternalServerErrorException;
import com.buldreinfo.exception.TooManyRequestsException;
import com.buldreinfo.exception.ValidationFailedException;
import com.buldreinfo.infrastructure.RequestContext;
import com.buldreinfo.io.StorageManager;
import com.buldreinfo.model.Media;
import com.buldreinfo.model.VideoInitPayload;
import com.buldreinfo.model.VideoInitResponse;
import com.buldreinfo.service.ImageService;
import com.buldreinfo.service.InstagramService;
import com.buldreinfo.service.MediaService;
import com.buldreinfo.service.VideoService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

@Tag(name = "Media")
@RestController
@RequestMapping("/media")
public class MediaController {
	private static final Logger logger = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
	private final ImageService imageService;
	private final InstagramService instagramService;
	private final MediaService mediaService;
	private final RegionRepository regionRepo;
	private final RequestContext requestContext;
	private final StorageManager storage;
	private final TaskExecutor videoProcessingExecutor;
	private final VideoService videoService;

	public MediaController(
			RequestContext requestContext, 
			StorageManager storage, 
			ImageService imageService, 
			VideoService videoService, 
			MediaService mediaService, 
			RegionRepository regionRepo, 
			InstagramService instagramService,
			@Qualifier(AsyncConfig.VIDEO_EXECUTOR_BEAN_NAME) TaskExecutor videoProcessingExecutor) {
		this.requestContext = requestContext;
		this.storage = storage;
		this.imageService = imageService;
		this.videoService = videoService;
		this.mediaService = mediaService;
		this.regionRepo = regionRepo;
		this.instagramService = instagramService;
		this.videoProcessingExecutor = videoProcessingExecutor;
	}

	@Operation(summary = "Move media to trash")
	@DeleteMapping
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	public ResponseEntity<Void> deleteMedia(@RequestParam(name = "id") int id) {
		if (id <= 0) throw new ValidationFailedException("Invalid id=" + id);
		var authUserId = requestContext.getAuthenticatedUserId();
		mediaService.deleteMedia(authUserId, id);
		return ResponseEntity.ok().build();
	}

	@Operation(summary = "Get Media by id")
	@GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
	public ResponseEntity<Media> getMedia(HttpServletRequest request, @RequestParam(name = "idMedia") int idMedia) {
		if (idMedia <= 0) throw new ValidationFailedException("Invalid idMedia=" + idMedia);
		var authUserId = requestContext.getAuthenticatedUserId();
		return ResponseEntity.ok(mediaService.getMedia(authUserId, idMedia, requestContext.getLanguageId(request)));
	}

	@Operation(summary = "Get media file by id")
	@ApiResponse(responseCode = "302", description = "Redirects to the generated or cached static asset URL hosted on S3 Storage, or - with download=true - to a signed storage URL that saves the original under its own name")
	@GetMapping("/file")
	public ResponseEntity<Void> getMediaFile(HttpServletRequest request,
			@RequestParam(name = "id") int id,
			@RequestParam(name = "isMovie") boolean isMovie,
			@RequestParam(name = "versionStamp", defaultValue = "0") long versionStamp,
			@RequestParam(name = "original", defaultValue = "false") boolean original,
			@RequestParam(name = "download", defaultValue = "false") boolean download,
			@RequestParam(name = "targetWidth", defaultValue = "0") int targetWidth,
			@RequestParam(name = "minDimension", defaultValue = "0") int minDimension,
			@RequestParam(name = "x", defaultValue = "0") int x,
			@RequestParam(name = "y", defaultValue = "0") int y,
			@RequestParam(name = "width", defaultValue = "0") int width,
			@RequestParam(name = "height", defaultValue = "0") int height) {

		// "Original" means the untouched upload — the stored movie file for a video, the stored JPEG for an image —
		// so it has to be answered before the isMovie branch below, which hands out the HLS master playlist.
		// Serving that manifest here is what made "Download Original" on a movie save a few hundred bytes of text.
		if (original) {
			String key = findOriginalKey(id, isMovie);
			return download ? createDownloadRedirect(key, id) : createRedirect(key, versionStamp);
		}

		if (isMovie) {
			String key = S3KeyGenerator.getWebHlsMaster(id);
			if (!storage.exists(key)) {
				throw new NoSuchElementException("Movie resource not found: " + key);
			}
			return createRedirect(key, versionStamp);
		}

		boolean webP = requestContext.acceptsWebp(request);
		StorageType outputType = webP ? StorageType.WEBP : StorageType.JPG;
		String key;

		if (targetWidth > 0 || minDimension > 0) {
			key = webP ? S3KeyGenerator.getWebWebpResized(id, targetWidth, minDimension) : S3KeyGenerator.getWebJpgResized(id, targetWidth, minDimension);
			if (storage.exists(key)) return createRedirect(key, versionStamp);
			return executeGenerationPipeline(key, versionStamp, () -> imageService.processResize(id, targetWidth, minDimension, key, outputType));
		}

		if (width > 0 && height > 0) {
			key = webP ? S3KeyGenerator.getWebWebpRegion(id, x, y, width, height) : S3KeyGenerator.getWebJpgRegion(id, x, y, width, height);
			if (storage.exists(key)) return createRedirect(key, versionStamp);
			return executeGenerationPipeline(key, versionStamp, () -> imageService.processCrop(id, x, y, width, height, key, outputType));
		}

		key = webP ? S3KeyGenerator.getWebWebp(id) : S3KeyGenerator.getWebJpg(id);
		if (storage.exists(key)) return createRedirect(key, versionStamp);
		return executeGenerationPipeline(key, versionStamp, () -> imageService.processStandard(id, key, outputType));
	}

	@Operation(summary = "Reorder media")
	@PatchMapping("/order")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	public ResponseEntity<Void> patchMediaOrder(@RequestParam(name = "id") int id,
			@RequestParam(name = "left", defaultValue = "false") boolean left,
			@RequestParam(name = "right", defaultValue = "false") boolean right) {
		if (id <= 0) throw new ValidationFailedException("Invalid id=" + id);
		if (!(left ^ right)) throw new ValidationFailedException("Specify either 'left' or 'right', not both.");
		var authUserId = requestContext.getAuthenticatedUserId();
		mediaService.shiftMediaPosition(authUserId, id, left, right);
		return ResponseEntity.ok().build();
	}

	@Operation(summary = "Add single image media item")
	@PostMapping(value = "/image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	public ResponseEntity<Media> postMediaImage(HttpServletRequest request, @RequestPart("json") Media m, @RequestPart("file") MultipartFile file) {
		if (m == null) throw new ValidationFailedException("Media payload is required");
		String originalFilename = file.getOriginalFilename();
		StorageType storageType = StorageType.fromFilename(originalFilename)
				.orElseThrow(() -> new ValidationFailedException("Unsupported file extension: " + originalFilename));
		var authUserId = requestContext.getAuthenticatedUserId();
		int newMediaId = mediaService.addMediaImage(authUserId, m, storageType, () -> {
			try {
				return file.getInputStream();
			} catch (IOException e) {
				throw new InternalServerErrorException("Failed to read uploaded file", e);
			}
		});
		return ResponseEntity.ok(mediaService.getMedia(authUserId, newMediaId, requestContext.getLanguageId(request)));
	}

	@Operation(summary = "Commit verified Instagram media to application storage")
	@PostMapping("/instagram-save")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	public ResponseEntity<Media> postMediaInstagramSave(
			HttpServletRequest request,
			@RequestHeader("X-Selected-Cdn-Url") String selectedCdnUrl,
			@RequestHeader("X-Selected-Is-Video") boolean isVideo,
			@RequestHeader("X-Selected-Media-Index") int mediaIndex,
			@RequestBody Media mediaPayload) {

		if (mediaPayload == null) throw new ValidationFailedException("Media payload missing");

		var authUserId = requestContext.getAuthenticatedUserId();
		if (mediaService.getDailyInstagramScrapeCount(authUserId) > 50) {
			throw new TooManyRequestsException("Daily limit reached");
		}

		mediaPayload.ensureCorrectMediaAssociations(authUserId);

		if (isVideo) {
			var storageType = StorageType.MP4;
			int id = mediaService.addMediaVideoPlaceholder(authUserId, mediaPayload, storageType);

			CompletableFuture.runAsync(() -> {
				try {
					byte[] videoData = fetchWithFallback(selectedCdnUrl, mediaPayload.embedUrl(), mediaIndex, authUserId);
					storage.uploadBytes(S3KeyGenerator.getOriginalMp4(id, storageType), videoData, storageType);
					videoService.processVideo(id, storageType, mediaPayload.thumbnailSeconds());
				} catch (Exception e) {
					throw new CompletionException(e);
				}
			}, videoProcessingExecutor);

			return ResponseEntity.ok(mediaService.getMedia(authUserId, id, requestContext.getLanguageId(request)));
		}

		byte[] imageData = fetchWithFallback(selectedCdnUrl, mediaPayload.embedUrl(), mediaIndex, authUserId);
		int newId = mediaService.addMediaImage(authUserId, mediaPayload, StorageType.JPG, () -> new ByteArrayInputStream(imageData));
		return ResponseEntity.ok(mediaService.getMedia(authUserId, newId, requestContext.getLanguageId(request)));
	}

	@Operation(summary = "Scrape Instagram URL metadata for frontend preview box")
	@PostMapping("/instagram-scrape")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	public ResponseEntity<List<InstagramService.InstagramMedia>> postMediaInstagramScrape(@RequestParam(name = "url") String url) {
		if (url == null || url.isBlank()) throw new ValidationFailedException("Instagram URL is required");
		var authUserId = requestContext.getAuthenticatedUserId();
		if (mediaService.getDailyInstagramScrapeCount(authUserId) > 50)
			throw new TooManyRequestsException("Daily limit reached");
		List<InstagramService.InstagramMedia> list = instagramService.resolveMedia(url);
		mediaService.logInstagramScrape(authUserId, url, list.size());
		return ResponseEntity.ok(list);
	}

	@Operation(summary = "Update Media SVG")
	@PostMapping("/svg")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	public ResponseEntity<Void> postMediaSvg(HttpServletRequest request, @RequestBody Media m) {
		if (m == null || m.identity() == null || m.identity().id() <= 0) throw new ValidationFailedException("Invalid media payload");
		var setup = requestContext.getSetup(request);
		var authUserId = requestContext.getAuthenticatedUserId();
		regionRepo.ensureAdminWriteRegion(setup, authUserId);
		mediaService.upsertMediaSvg(m);
		return ResponseEntity.ok().build();
	}

	@Operation(summary = "Signal direct video upload completion and trigger async background processing")
	@PostMapping("/video/{id}/complete")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	public ResponseEntity<Void> postMediaVideoComplete(@PathVariable(name = "id") int id) {
		if (id <= 0) throw new ValidationFailedException("Invalid id=" + id);
		var authUserId = requestContext.getAuthenticatedUserId();
		Media m = mediaService.getMedia(authUserId, id, 0); // 0 = canonical labels; the response is empty and only isMovie/uploadedByMe are checked
		if (!m.isMovie()) throw new ValidationFailedException("Target is not a video");
		if (!m.uploadedByMe()) throw new ForbiddenException("Permission denied");

		CompletableFuture.runAsync(() -> {
			try {
				var storageType = StorageType.fromExtension(m.suffix()).orElseThrow();
				videoService.processVideo(id, storageType, m.thumbnailSeconds());
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}, videoProcessingExecutor)
		.exceptionally(ex -> {
			logger.error("Async video error for id=" + id, ex);
			return null;
		});

		return ResponseEntity.ok().build();
	}

	@Operation(summary = "Add embedded external video (YouTube/Vimeo)")
	@PostMapping("/video/embed")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	public ResponseEntity<Media> postMediaVideoEmbed(HttpServletRequest request, @RequestBody Media media) {
		if (media == null || media.embedUrl() == null || media.embedUrl().isBlank()) throw new ValidationFailedException("Embed URL is required");
		String url = media.embedUrl().toLowerCase();
		if (!url.contains("youtube.com") && !url.contains("youtu.be") && !url.contains("vimeo.com")) throw new ValidationFailedException("Unsupported provider");
		try {
			URI.create(media.embedUrl()).toURL();
		} catch (Exception e) {
			logger.warn(e.getMessage(), e);
			throw new ValidationFailedException("Malformed URL");
		}
		var authUserId = requestContext.getAuthenticatedUserId();
		int newId = mediaService.addMediaVideoEmbed(authUserId, media, StorageType.MP4);
		// An own virtual thread, not CompletableFuture.runAsync() without an executor: that runs on
		// ForkJoinPool.commonPool(), and saveImage() in turn blocks in join() on the image pool, so a slow embed
		// download would park one of the common pool's few workers.
		Thread.ofVirtual().name("embed-thumbnail-" + newId).start(() -> {
			try {
				var thumb = imageService.readFromEmbedUrl(media.embedUrl());
				try {
					imageService.saveImage(newId, thumb);
				} finally {
					thumb.flush();
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				logger.error("Async embed thumbnail failed for id=" + newId, e);
			} catch (Exception e) {
				logger.error("Async embed thumbnail failed for id=" + newId, e);
			}
		});
		return ResponseEntity.ok(mediaService.getMedia(authUserId, newId, requestContext.getLanguageId(request)));
	}

	@Operation(summary = "Initiate video upload to get a presigned storage URL")
	@PostMapping("/video/initiate")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	public ResponseEntity<VideoInitResponse> postMediaVideoInitiate(@RequestBody VideoInitPayload payload) {
		if (payload == null || payload.media() == null) throw new ValidationFailedException("Video payload or media is missing");
		if (payload.fileSize() > StorageManager.MAX_VIDEO_UPLOAD_BYTES) throw new ValidationFailedException("Video exceeds maximum allowed size");
		StorageType storageType = StorageType.fromMimeType(payload.contentType())
				.orElseThrow(() -> new ValidationFailedException("Unsupported video content type: " + payload.contentType()));
		if (!storageType.isMovie()) throw new ValidationFailedException("Provided format is not a video type.");
		var authUserId = requestContext.getAuthenticatedUserId();
		int newMediaId = mediaService.addMediaVideoPlaceholder(authUserId, payload.media(), storageType);
		String presignedUrl = storage.generatePresignedPutUrl(
				S3KeyGenerator.getOriginalMp4(newMediaId, storageType),
				storageType.getMimeType(),
				payload.fileSize()
				);
		return ResponseEntity.ok(new VideoInitResponse(newMediaId, presignedUrl));
	}

	@Operation(summary = "Update media (optionally refresh the thumbnail of an embedded YouTube/Vimeo video)")
	@PutMapping
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	public ResponseEntity<Void> putMedia(@RequestBody Media m, @RequestParam(name = "refreshEmbedThumbnail", defaultValue = "false") boolean refreshEmbedThumbnail) {
		if (m == null || m.identity() == null || m.identity().id() <= 0) {
			throw new ValidationFailedException("Invalid mediaId");
		}
		var authUserId = requestContext.getAuthenticatedUserId();
		mediaService.updateMedia(authUserId, m, refreshEmbedThumbnail);
		return ResponseEntity.ok().build();
	}

	@Operation(summary = "Update media rotation (allowed for administrators + user who uploaded specific image)")
	@PutMapping("/jpeg/rotate")
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH_SECURITY_SCHEME)
	public ResponseEntity<Void> putMediaJpegRotate(@RequestParam(name = "idMedia") int idMedia, @RequestParam(name = "degrees") int degrees) {
		if (idMedia <= 0) {
			throw new ValidationFailedException("Invalid idMedia");
		}
		if (degrees != 90 && degrees != 180 && degrees != 270) {
			throw new ValidationFailedException("Invalid rotation degrees. Must be 90, 180, or 270.");
		}
		var authUserId = requestContext.getAuthenticatedUserId();
		mediaService.rotateMedia(authUserId, idMedia, degrees);
		return ResponseEntity.ok().build();
	}

	/**
	 * The key of the untouched upload behind {@code id}: the original JPEG for an image, or the original movie file
	 * for a video. Which container a movie was uploaded in is not recorded, so {@link StorageType#MOVIE_SOURCE_TYPES}
	 * is probed in turn — one existence check per candidate, which the existence cache turns into a single HEAD
	 * request per container ever. An embedded video (YouTube/Vimeo/Instagram) has no original at all and ends up in
	 * the {@link NoSuchElementException} below.
	 */
	private String findOriginalKey(int id, boolean isMovie) {
		List<String> candidates = isMovie
				? StorageType.MOVIE_SOURCE_TYPES.stream().map(type -> S3KeyGenerator.getOriginalMp4(id, type)).toList()
				: List.of(S3KeyGenerator.getOriginalJpg(id));
		for (String candidate : candidates) {
			if (storage.exists(candidate)) {
				return candidate;
			}
		}
		throw new NoSuchElementException("Original not found for id: " + id + ", looked for " + candidates);
	}

	/**
	 * Hand the browser a URL that saves the original instead of displaying it.
	 * <p>
	 * The proxy URL {@link #createRedirect} answers with is served as {@code Content-Disposition: inline}, so a
	 * browser pointed at it for a movie plays the movie in the tab. A client cannot paper over that either: the
	 * route the frontend used to take — {@code downloadFileWithProgress} — assembled the whole response in a JS
	 * Blob before saving it, and an original movie is free to be hundreds of MB (media 23263 is 731 MB, against
	 * the 800 MB upload limit), which a phone will not hold in memory — so "Download Original" did nothing at all
	 * on mobile while working on a desktop. Answering with a signed URL that carries
	 * {@code Content-Disposition: attachment} lets the browser stream the file straight to disk, resume it when
	 * the connection drops, and keeps the app out of the memory question entirely.
	 * <p>
	 * The redirect itself is never cached: it is signed and short-lived, so a client has to ask for a fresh one
	 * per download.
	 */
	private ResponseEntity<Void> createDownloadRedirect(String key, int id) {
		String extension = StorageType.fromFilename(key).map(StorageType::getExtension).orElse("bin");
		String contentDisposition = ContentDisposition.attachment().filename(id + "." + extension).build().toString();
		return ResponseEntity.status(HttpStatus.FOUND)
				.header(HttpHeaders.LOCATION, storage.generatePresignedDownloadUrl(key, contentDisposition))
				.cacheControl(CacheControl.noStore())
				.build();
	}

	/**
	 * Redirect to an object on storage. The Location carries the media version stamp ({@code ?v=}), which makes
	 * the redirect — and the image behind it — safe to cache for a long time: any edit that changes the image
	 * produces a new stamp in the API payload, and therefore a new URL.
	 * <p>
	 * {@code Vary: Accept} is required because the target differs for WebP-capable clients; without it a cache
	 * could serve one format's redirect to a client that asked for the other.
	 */
	private ResponseEntity<Void> createRedirect(String key, long version) {
		return ResponseEntity.status(HttpStatus.FOUND)
				.header(HttpHeaders.LOCATION, StorageManager.getPublicUrl(key, version))
				.header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
				.cacheControl(redirectCacheControl(version))
				.build();
	}

	/**
	 * A redirect whose Location is version-stamped never changes, so clients can keep it (and skip one request
	 * per image). Without a stamp the target may be replaced in place — rotation overwrites the same keys —
	 * so only cache it briefly and revalidate.
	 */
	private CacheControl redirectCacheControl(long version) {
		return version != 0L
				? CacheControl.maxAge(365, TimeUnit.DAYS).cachePublic().immutable()
				: CacheControl.maxAge(1, TimeUnit.DAYS).mustRevalidate();
	}

	private ResponseEntity<Void> executeGenerationPipeline(String key, long version, Supplier<String> task) {
		String redirectKey = task.get();
		if (redirectKey == null || redirectKey.isBlank()) {
			throw new NoSuchElementException("Generated resource not found at key: " + key);
		}
		return createRedirect(redirectKey, version);
	}

	private byte[] fetchWithFallback(String cdnUrl, String embedUrl, int mediaIndex, Optional<Integer> authUserId) {
		URI validatedUri = InstagramService.validateUrl(cdnUrl, "cdninstagram.com", "fbcdn.net");
		try {
			return instagramService.fetchMediaBytes(validatedUri);
		} catch (Exception e) {
			logger.warn("Initial CDN fetch failed for URL: {} - attempting Apify fallback", cdnUrl, e);
			try {
				URI validatedEmbedUri = InstagramService.validateUrl(embedUrl, "instagram.com");
				List<InstagramService.InstagramMedia> fresh = instagramService.resolveMedia(validatedEmbedUri.toString());

				InstagramService.InstagramMedia target = fresh.stream()
						.filter(md -> md.mediaIndex() == mediaIndex)
						.findFirst()
						.orElse(fresh.get(0));

				mediaService.logInstagramScrape(authUserId, validatedEmbedUri.toString(), fresh.size());

				URI freshUri = InstagramService.validateUrl(target.cdnUrl(), "cdninstagram.com", "fbcdn.net");
				return instagramService.fetchMediaBytes(freshUri);
			} catch (Exception fallbackException) {
				logger.error("Apify fallback also failed for embed URL: {}", embedUrl, fallbackException);
				throw new RuntimeException("Failed to fetch Instagram media from CDN. The CDN hostname ('cdninstagram.com' / 'fbcdn.net') could not be resolved. This is likely a DNS resolution issue in the server environment. Original error: " + e.getMessage(), e);
			}
		}
	}
}