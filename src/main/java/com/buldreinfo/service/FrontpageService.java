package com.buldreinfo.service;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import com.buldreinfo.beans.Setup;
import com.buldreinfo.dao.FrontpageRepository;
import com.buldreinfo.exception.InternalServerErrorException;
import com.buldreinfo.infrastructure.CacheConstants;
import com.buldreinfo.model.Frontpage;

@Service
public class FrontpageService {
	/** Upper bound for the fan-out below: a request must fail instead of hanging forever when a query gets stuck. */
	private static final long FANOUT_TIMEOUT_SECONDS = 30;

	private final FrontpageRepository frontpageRepo;

	public FrontpageService(FrontpageRepository frontpageRepo) {
		this.frontpageRepo = frontpageRepo;
	}

	// sync = true lets concurrent anonymous visitors for the same region:language share one loader. That is only
	// safe because getFrontpage() is bounded: the loader holds the cache key lock while it runs, so an unbounded
	// fan-out here would park every queued visitor as well.
	@Cacheable(value = CacheConstants.FRONTPAGE_CACHE_NAME, key = "#setup.idRegion() + ':' + #setup.idLanguage()", sync = true)
	public Frontpage getAnonymousFrontpage(Setup setup) {
		return getFrontpage(Optional.empty(), setup);
	}

	public Frontpage getAuthenticatedFrontpage(int authUserId, Setup setup) {
		return getFrontpage(Optional.of(authUserId), setup);
	}

	private Frontpage getFrontpage(Optional<Integer> userId, Setup setup) {
		// supplyAsync() without an executor runs on ForkJoinPool.commonPool(), which has availableProcessors - 1
		// workers and is shared with the pdf/image jobs. Blocking db work there starves the pool: when its few
		// workers are stuck, every /frontpage request parks forever in join(). Use own virtual threads, as Meta,
		// AreaService and SectorService do.
		var executor = Executors.newVirtualThreadPerTaskExecutor();
		try {
			var statsFuture = CompletableFuture.supplyAsync(() -> frontpageRepo.getFrontpageStats(userId, setup), executor);
			var pinnedAreasFuture = CompletableFuture.supplyAsync(() -> frontpageRepo.getFrontpagePinnedAreas(userId, setup), executor);
			var randomMediaFuture = CompletableFuture.supplyAsync(() -> frontpageRepo.getFrontpageRandomMedia(setup), executor);
			var firstAscentsFuture = CompletableFuture.supplyAsync(() -> frontpageRepo.getFrontpageFirstAscents(userId, setup), executor);
			var newestCommentsFuture = CompletableFuture.supplyAsync(() -> frontpageRepo.getFrontpageNewestAscents(userId, setup), executor);
			var newestMediaFuture = CompletableFuture.supplyAsync(() -> frontpageRepo.getFrontpageNewestMedia(userId, setup), executor);
			var lastCommentsFuture = CompletableFuture.supplyAsync(() -> frontpageRepo.getFrontpageLastComments(userId, setup), executor);
			awaitAll(CompletableFuture.allOf(statsFuture, pinnedAreasFuture, randomMediaFuture, firstAscentsFuture, newestCommentsFuture, newestMediaFuture, lastCommentsFuture));
			return new Frontpage(
					statsFuture.join(),
					pinnedAreasFuture.join(),
					randomMediaFuture.join(),
					firstAscentsFuture.join(),
					newestCommentsFuture.join(),
					newestMediaFuture.join(),
					lastCommentsFuture.join()
					);
		} finally {
			// Nothing is left running on the happy path; on a timeout this abandons the stuck tasks so the
			// request thread (and the sync cache loader lock) is released instead of waiting for them.
			executor.shutdownNow();
		}
	}

	private static void awaitAll(CompletableFuture<?> fanout) {
		try {
			fanout.get(FANOUT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		} catch (TimeoutException e) {
			throw new InternalServerErrorException("Loading frontpage timed out after " + FANOUT_TIMEOUT_SECONDS + "s", e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new InternalServerErrorException("Interrupted while loading frontpage", e);
		} catch (ExecutionException e) {
			throw new InternalServerErrorException("Failed to load frontpage", e.getCause() != null ? e.getCause() : e);
		}
	}
}
