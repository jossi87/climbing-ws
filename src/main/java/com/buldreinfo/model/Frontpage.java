package com.buldreinfo.model;

import java.time.LocalDateTime;
import java.util.List;

public record Frontpage(FrontpageStats stats,
		List<FrontpagePinnedArea> pinnedAreas,
		List<FrontpageRandomMedia> randomMedia,
		List<FrontpageFirstAscent> firstAscents,
		List<FrontpageRecentAscent> recentAscents,
		List<FrontpageNewestMedia> newestMedia,
		List<FrontpageLastComment> lastComments) {
	public record FrontpageStats(int areas, int problems, int ticks) {}
	public record FrontpagePinnedArea(int areaId, String areaName, String regionName) {}
	public record FrontpageRandomMedia(MediaIdentity identity, int width, int height, int idArea, String area, int idSector, String sector, int idProblem, String problem, String grade, User photographer, List<User> tagged) {}
	public record FrontpageFirstAscent(LocalDateTime timestamp, int areaId, String areaName,
			int problemId, boolean problemLockedAdmin, boolean problemLockedSuperadmin, String problemName, String problemSubtype, boolean problemTradGear,
			String grade, List<User> users) {}
	public record FrontpageRecentAscent(LocalDateTime timestamp, int areaId, String areaName,
			int problemId, boolean problemLockedAdmin, boolean problemLockedSuperadmin, String problemName, String problemSubtype, boolean problemTradGear, String grade,
			User u, boolean repeat) {}
	public record FrontpageNewestMedia(MediaIdentity identity, boolean isMovie, boolean is360,
			int problemId, boolean problemLockedAdmin, boolean problemLockedSuperadmin, String problemName, String grade) {}
	public record FrontpageLastComment(LocalDateTime timestamp, int areaId, String areaName,
			int problemId, boolean problemLockedAdmin, boolean problemLockedSuperadmin, String problemName,
			User u, String comment) {}
}