package dev.moderncities.preview;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.google.gson.Gson;
import dev.moderncities.plan.CityPlan;
import dev.moderncities.plan.CityPlanner;
import dev.moderncities.plan.SiteSelector;

final class ScaleEvidence {
    private record Timing(double site, double plan, double exactSurvey, double layout, double total) {}
    private record Evidence(long seed, int radius, Timing timing, int rejected, int widenings,
            Geometry plan) {}

    private ScaleEvidence() {}

    static void write(long seed, int radius, CityPlanner.Result result, long elapsed) throws IOException {
        var timing = new Timing(seconds(result.siteNanos()), seconds(result.planNanos()),
                seconds(result.surveyNanos()), seconds(result.layoutNanos()), seconds(elapsed));
        var plan = result.plan();
        // The relief and tile arrays are unnecessary for graph and polygon measurements.
        Geometry geometry = plan == null ? null : new Geometry(plan.site(), plan.streets(), plan.blocks(), plan.water());
        var evidence = new Evidence(seed, radius, timing, result.rejected(),
                result.wideningPasses(), geometry);
        Files.writeString(Path.of("scale-" + radius + ".json"), new Gson().toJson(evidence));
    }

    private record Geometry(SiteSelector.Site site, List<CityPlan.Street> streets,
            List<CityPlan.Block> blocks, CityPlan.Water water) {}

    private static double seconds(long nanos) {
        return nanos / 1e9;
    }
}
