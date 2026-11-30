package ch.bbw.trips.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * Credentials come from the default AWS SDK provider chain: env vars
 * (AWS_ACCESS_KEY_ID/_SECRET_ACCESS_KEY/_SESSION_TOKEN, used locally/in
 * docker-compose) or the ECS task role (used in production) - no explicit
 * credentials provider needed here.
 */
@Configuration
public class S3Config {

	@Bean
	public S3Client s3Client(@Value("${aws.region}") String region) {
		return S3Client.builder().region(Region.of(region)).build();
	}

	@Bean
	public S3Presigner s3Presigner(@Value("${aws.region}") String region) {
		return S3Presigner.builder().region(Region.of(region)).build();
	}
}
