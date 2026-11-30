package ch.bbw.trips.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;

/**
 * Bilder-Storage auf S3 (RefCard05) statt eines lokalen Volumes. GET liefert
 * einen 302 auf eine presigned URL, statt die Bytes selbst zu proxien - der
 * Bucket kann damit privat bleiben, der Zugriff läuft ausschliesslich über
 * die IAM-Rolle des Backend-Tasks.
 */
@RestController
@RequestMapping("/v1/images")
public class ImageController {

	private final S3Client s3Client;
	private final S3Presigner s3Presigner;
	private final String bucketName;

	public ImageController(S3Client s3Client, S3Presigner s3Presigner,
							@Value("${aws.s3.bucket-name}") String bucketName) {
		this.s3Client = s3Client;
		this.s3Presigner = s3Presigner;
		this.bucketName = bucketName;
	}

	@PostMapping
	public ResponseEntity<ImageUploadResponse> upload(@RequestParam("file") MultipartFile file) throws IOException {
		String key = UUID.randomUUID() + extensionOf(file.getOriginalFilename());

		try {
			s3Client.putObject(
					PutObjectRequest.builder()
							.bucket(bucketName)
							.key(key)
							.contentType(file.getContentType())
							.build(),
					RequestBody.fromInputStream(file.getInputStream(), file.getSize()));
		} catch (SdkException e) {
			throw new ImageStorageException(
					"Upload nach S3 fehlgeschlagen (Bucket '" + bucketName + "'): " + e.getMessage(), e);
		}

		return ResponseEntity.status(HttpStatus.CREATED).body(new ImageUploadResponse(key));
	}

	@GetMapping("/{key}")
	public ResponseEntity<Void> get(@PathVariable String key) {
		URI presignedUrl;
		try {
			presignedUrl = s3Presigner.presignGetObject(GetObjectPresignRequest.builder()
					.signatureDuration(Duration.ofMinutes(15))
					.getObjectRequest(GetObjectRequest.builder().bucket(bucketName).key(key).build())
					.build()).url().toURI();
		} catch (Exception e) {
			throw new ImageStorageException("Presigned URL konnte nicht erzeugt werden: " + e.getMessage(), e);
		}
		return ResponseEntity.status(HttpStatus.FOUND).location(presignedUrl).build();
	}

	@DeleteMapping("/{key}")
	public ResponseEntity<Void> delete(@PathVariable String key) {
		try {
			s3Client.deleteObject(DeleteObjectRequest.builder().bucket(bucketName).key(key).build());
		} catch (SdkException e) {
			throw new ImageStorageException("Löschen auf S3 fehlgeschlagen: " + e.getMessage(), e);
		}
		return ResponseEntity.noContent().build();
	}

	private static String extensionOf(String filename) {
		if (filename == null) {
			return "";
		}
		int dot = filename.lastIndexOf('.');
		return dot >= 0 ? filename.substring(dot) : "";
	}

	public record ImageUploadResponse(String key) {
	}
}
