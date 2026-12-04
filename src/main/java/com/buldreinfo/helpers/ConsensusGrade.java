package com.buldreinfo.helpers;

import java.util.List;

import com.buldreinfo.model.Grade;

/**
 * Resolves the consensus grade of a problem from the average weight of its votes.
 *
 * <p>Votes are weighted equally (the caller averages the grade weights), but "intermediate" grades such as
 * {@code 7-/7} are midpoints between two real grades and must never be produced as a consensus on their own.
 * The nearest non-intermediate grade wins; ties go to the harder grade (round-half-up). A problem whose first
 * ascensionist picked an intermediate grade keeps that grade as a candidate, so a route graded {@code 7-/7} by
 * its FA can still settle on {@code 7-/7} when the votes split evenly around it.
 */
public final class ConsensusGrade {
	private static final double EPSILON = 1e-9;

	private ConsensusGrade() {
	}

	/**
	 * @param grades        the grades of the problem's grade system, ordered by weight
	 * @param averageWeight the average weight of all votes, or {@code null} when there are none
	 * @param faGradeId     the grade the first ascensionist suggested
	 * @return the id of the resolved grade (falls back to {@code faGradeId})
	 */
	public static int resolve(List<Grade> grades, Double averageWeight, int faGradeId) {
		if (averageWeight == null) {
			return faGradeId;
		}
		Grade best = null;
		double bestDistance = Double.MAX_VALUE;
		for (Grade grade : grades) {
			if ("n/a".equals(grade.grade())) {
				continue;
			}
			if (grade.intermediate() && grade.id() != faGradeId) {
				continue;
			}
			double distance = Math.abs(grade.weight() - averageWeight);
			boolean nearer = distance < bestDistance - EPSILON;
			boolean tieButHarder = Math.abs(distance - bestDistance) <= EPSILON && best != null && grade.weight() > best.weight();
			if (nearer || tieButHarder) {
				best = grade;
				bestDistance = distance;
			}
		}
		return best == null ? faGradeId : best.id();
	}
}
