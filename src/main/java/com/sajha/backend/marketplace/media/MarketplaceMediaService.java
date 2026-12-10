package com.sajha.backend.marketplace.media;

import com.cloudinary.Cloudinary;
import com.cloudinary.utils.ObjectUtils;
import com.sajha.backend.api.ApiProblem;
import com.sajha.backend.marketplace.ListingRepository;
import com.sajha.backend.user.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Stores sanitized images in Cloudinary for hosted environments, and on disk
 * only in the explicitly authorized localhost development profile.
 *
 * Cloudinary assets are uploaded as authenticated assets; the public-facing
 * GET /api/v1/media/{id} endpoint serves them only for active listings.
 */
@Service
public class MarketplaceMediaService {
    private static final Logger log = LoggerFactory.getLogger(MarketplaceMediaService.class);
    private final ListingMediaRepository media;
    private final ListingRepository listings;
    private final UserRepository users;
    private final Environment environment;
    private final Path root;
    private final boolean localEnabled;
    private final Cloudinary cloudinary;
    private final HttpClient imageClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();

    // Keep the original constructor signature so existing Spring wiring and
    // direct-construction tests are not forced to change.
    public MarketplaceMediaService(ListingMediaRepository media, ListingRepository listings,
                                   UserRepository users, Environment environment,
                                   @Value("${app.media.local-enabled:false}") boolean enabled,
                                   @Value("${app.media.local-directory:${user.home}/.sajha-dev-media}") String directory) {
        this.media = media;
        this.listings = listings;
        this.users = users;
        this.environment = environment;
        this.localEnabled = enabled;
        this.root = Path.of(directory).toAbsolutePath().normalize();

        String cloudName = environment.getProperty("CLOUDINARY_CLOUD_NAME", "");
        String apiKey = environment.getProperty("CLOUDINARY_API_KEY", "");
        String apiSecret = environment.getProperty("CLOUDINARY_API_SECRET", "");
        boolean anySet = !cloudName.isBlank() || !apiKey.isBlank() || !apiSecret.isBlank();
        boolean allSet = !cloudName.isBlank() && !apiKey.isBlank() && !apiSecret.isBlank();
        if (anySet && !allSet) {
            throw new IllegalStateException("Cloudinary configuration is incomplete");
        }
        this.cloudinary = allSet ? new Cloudinary(ObjectUtils.asMap(
            "cloud_name", cloudName,
            "api_key", apiKey,
            "api_secret", apiSecret,
            "secure", true
        )) : null;
    }

    private boolean isLocalProfile() {
        return Arrays.asList(environment.getActiveProfiles()).contains("local");
    }

    private void ensureLocal() {
        String bind = environment.getProperty("server.address", "");
        if (!localEnabled || !isLocalProfile()
                || !Set.of("127.0.0.1", "localhost", "::1").contains(bind)) {
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "LOCAL_MEDIA_DISABLED",
                "Local image storage requires local profile and loopback-only server binding");
        }
    }

    private void ensureStorage() {
        if (isLocalProfile()) {
            ensureLocal();
        } else if (cloudinary == null) {
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "CLOUDINARY_NOT_CONFIGURED",
                "Cloud image storage has not been configured on this server");
        }
    }

    private Path safeFile(String key) {
        if (!key.matches("[a-f0-9-]{36}\\.(jpg|png)")) {
            throw notFound();
        }
        Path candidate = root.resolve(key).normalize();
        if (!candidate.getParent().equals(root)) {
            throw new IllegalStateException("Invalid media path");
        }
        return candidate;
    }

    private String cloudPublicId(String key) {
        if (!key.matches("[a-f0-9-]{36}\\.(jpg|png)")) {
            throw notFound();
        }
        return key.substring(0, key.lastIndexOf('.'));
    }

    private ApiProblem notFound() {
        return new ApiProblem(HttpStatus.NOT_FOUND, "MEDIA_NOT_FOUND", "Image not found");
    }

    private void requireVerified(String userId) {
        var user = users.findById(userId).orElseThrow(() -> new ApiProblem(
            HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Account not found"));
        if (!user.isPhoneVerified()) {
            throw new ApiProblem(HttpStatus.FORBIDDEN, "PHONE_NOT_VERIFIED",
                "Verify your phone before uploading images");
        }
    }

    private void deleteStoredQuietly(String key) {
        if (isLocalProfile()) {
            try {
                Files.deleteIfExists(safeFile(key));
            } catch (IOException ex) {
                log.warn("Could not delete local staged image {}", key, ex);
            }
        } else if (cloudinary != null) {
            try {
                cloudinary.uploader().destroy(cloudPublicId(key), ObjectUtils.asMap(
                    "resource_type", "image", "type", "authenticated", "invalidate", true));
            } catch (IOException ex) {
                log.warn("Could not delete Cloudinary staged image {}", key, ex);
            }
        }
    }

    private void purgeOldStaged(String userId) {
        var stale = media.findByOwnerIdAndListingIdIsNullAndCreatedAtBefore(
            userId, Instant.now().minus(Duration.ofHours(24)));
        for (var entry : stale) {
            media.delete(entry);
            deleteStoredQuietly(entry.getStorageKey());
        }
        media.flush();
    }

    private void store(String key, ImageSafety.Clean clean) throws IOException {
        if (isLocalProfile()) {
            Files.createDirectories(root);
            try {
                Files.write(safeFile(key), clean.bytes(),
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (IOException ex) {
                Files.deleteIfExists(safeFile(key));
                throw ex;
            }
        } else {
            // Keep the DB storage_key in the original UUID.jpg/png format.
            // The Cloudinary public_id is the UUID without the extension.
            Map<?, ?> result = cloudinary.uploader().upload(clean.bytes(), ObjectUtils.asMap(
                "public_id", cloudPublicId(key),
                "resource_type", "image",
                "type", "authenticated",
                "overwrite", false,
                "unique_filename", false
            ));
            if (!"authenticated".equals(result.get("type"))
                    || !cloudPublicId(key).equals(result.get("public_id"))) {
                throw new IOException("Cloudinary did not confirm the expected authenticated asset");
            }
        }
    }

    @Transactional
    public Map<String, Object> stage(String userId, MultipartFile incoming) {
        ensureStorage();
        requireVerified(userId);
        purgeOldStaged(userId);
        if (media.countByOwnerIdAndListingIdIsNull(userId) >= 12) {
            throw new ApiProblem(HttpStatus.TOO_MANY_REQUESTS, "STAGING_LIMIT",
                "Too many pending uploads. Complete a listing or try again tomorrow");
        }
        if (incoming == null || incoming.isEmpty()
                || incoming.getSize() > ImageSafety.MAX_INPUT_BYTES) {
            throw new ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_IMAGE",
                "Choose an image under 4 MB");
        }
        byte[] input;
        try {
            input = incoming.getBytes();
        } catch (IOException ex) {
            throw new ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_IMAGE",
                "Could not read uploaded image");
        }
        ImageSafety.Clean clean = ImageSafety.clean(input);
        String key = UUID.randomUUID() + "." + clean.extension();
        try {
            store(key, clean);
        } catch (IOException | RuntimeException ex) {
            log.error("Cloudinary image upload failed", ex);
            throw new ApiProblem(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "MEDIA_STORAGE_FAILURE",
                    "Image upload failed. Please try again."
            );
        }
        try {
            var record = media.saveAndFlush(new ListingMedia(
                userId, key, clean.mime(), clean.bytes().length));
            return Map.of("id", record.getId(), "url", "/api/v1/media/" + record.getId());
        } catch (RuntimeException ex) {
            deleteStoredQuietly(key);
            throw ex;
        }
    }

    /** Only images attached to active listings may be delivered. */
    @Transactional(readOnly = true)
    public Served publicImage(String mediaId) {
        ensureStorage();
        var image = media.findById(mediaId).orElseThrow(this::notFound);
        if (image.getListingId() == null) throw notFound();
        var listing = listings.findById(image.getListingId()).orElseThrow(this::notFound);
        if (!"active".equals(listing.getStatus())) throw notFound();

        if (isLocalProfile()) {
            try {
                return new Served(image.getMimeType(),
                    Files.readAllBytes(safeFile(image.getStorageKey())));
            } catch (IOException ex) {
                throw notFound();
            }
        }
        // Sign the authenticated Cloudinary URL on the server, but never
        // reveal it to Flutter. The existing media endpoint proxies the bytes.
        String signedUrl = cloudinary.url().secure(true).signed(true)
            .type("authenticated").generate(image.getStorageKey());
        HttpRequest request = HttpRequest.newBuilder(URI.create(signedUrl))
            .GET().timeout(Duration.ofSeconds(20)).build();
        try {
            HttpResponse<byte[]> response = imageClient.send(request,
                HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200 || response.body().length > 12_000_000) {
                throw notFound();
            }
            return new Served(image.getMimeType(), response.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE,
                "MEDIA_DELIVERY_FAILURE", "Image temporarily unavailable");
        } catch (IOException ex) {
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE,
                "MEDIA_DELIVERY_FAILURE", "Image temporarily unavailable");
        }
    }

    public record Served(String contentType, byte[] body) {}

    @Transactional(readOnly = true)
    public List<String> urlsForListing(String listingId) {
        return media.findByListingIdOrderBySortOrderAsc(listingId).stream()
            .map(item -> "/api/v1/media/" + item.getId()).toList();
    }

    /** Called in the same transaction as listing CREATE/PATCH. */
    public void applyListingMedia(String ownerId, String listingId, List<String> ids) {
        if (ids == null) return;
        if (ids.size() > 5 || ids.size() != new HashSet<>(ids).size()) {
            throw new ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_MEDIA",
                "Select up to five unique images");
        }
        if (!ids.isEmpty()) ensureStorage();
        List<ListingMedia> current = media.findByListingIdOrderBySortOrderAsc(listingId);
        Map<String, ListingMedia> selected = new LinkedHashMap<>();
        for (String id : ids) {
            ListingMedia entry = media.findById(id).orElseThrow(this::notFound);
            if (!ownerId.equals(entry.getOwnerId())
                    || (entry.getListingId() != null
                        && !listingId.equals(entry.getListingId()))) {
                throw new ApiProblem(HttpStatus.FORBIDDEN, "MEDIA_FORBIDDEN",
                    "Image does not belong to this account/listing");
            }
            selected.put(id, entry);
        }
        for (ListingMedia entry : current) {
            if (!selected.containsKey(entry.getId())) entry.detach();
        }
        int order = 0;
        for (ListingMedia entry : selected.values()) entry.attach(listingId, order++);
        media.saveAll(current);
        media.saveAll(selected.values());
        media.flush();
    }
}
