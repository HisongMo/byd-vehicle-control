package com.qcby.vehiclecontrol;

import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class VehicleStatus {
    private static final Pattern NUMBER = Pattern.compile("^[+-]?\\d+(?:\\.\\d+)?");
    private static final String[] CORE_FIELDS = {"elecPercent", "oilPercent", "evEndurance",
            "oilEndurance", "enduranceMileage", "totalMileage", "recentlyFiftyAverageEle",
            "recentlyFiftyAverageFuel", "totalConsumption", "chargingPower", "remainingHours",
            "remainingMinutes", "speed", "leftFrontDoorLock", "rightFrontDoorLock",
            "leftRearDoorLock", "rightRearDoorLock", "okLight"};
    private static final String[] DOORS = {"leftFrontDoor", "rightFrontDoor", "leftRearDoor", "rightRearDoor"};
    private static final String[] WINDOWS = {"leftFrontWindow", "rightFrontWindow", "leftRearWindow", "rightRearWindow"};
    private static final String[] POSITIONS = {"左前", "右前", "左后", "右后"};

    enum Target { REACHED, DIFFERENT, UNKNOWN }

    final long receivedAt = System.currentTimeMillis();
    private final List<JSONObject> fields = new ArrayList<>();

    static VehicleStatus from(JSONObject json) {
        VehicleStatus status = new VehicleStatus();
        status.collect(json, 0);
        return status;
    }

    private void collect(JSONObject json, int depth) {
        fields.add(json);
        if (depth == 3) return;
        for (String key : new String[]{"data", "result", "vehicleState", "vehicle", "status", "vehicleInfo"}) {
            JSONObject child = json.optJSONObject(key);
            if (child == null) {
                String value = json.optString(key).trim();
                if (value.startsWith("{")) {
                    try {
                        child = new JSONObject(value);
                    } catch (JSONException ignored) {
                        // Some backends send a status label in the same field.
                    }
                }
            }
            if (child != null) collect(child, depth + 1);
        }
    }

    String value(String name) {
        for (JSONObject object : fields) {
            Object value = object.opt(name);
            if (value instanceof Number || value instanceof String) {
                String text = value.toString().trim();
                if (!text.isEmpty() && !text.equals("--") && !text.equalsIgnoreCase("null")) return text;
            }
        }
        return null;
    }

    boolean hasData() {
        for (String field : CORE_FIELDS) if (value(field) != null) return true;
        return false;
    }

    List<String> warnings() {
        List<String> unlocked = new ArrayList<>();
        List<String> openWindows = new ArrayList<>();
        for (int i = 0; i < POSITIONS.length; i++) {
            if (Integer.valueOf(1).equals(integer(value(DOORS[i] + "Lock")))) {
                unlocked.add(POSITIONS[i]);
            }
            // The vehicle protocol reports windows as 1 = closed, 2 = open.
            if (Integer.valueOf(2).equals(integer(value(WINDOWS[i])))) {
                openWindows.add(POSITIONS[i]);
            }
        }
        List<String> result = new ArrayList<>();
        if (!unlocked.isEmpty()) result.add("车门未锁 · " + String.join("、", unlocked));
        if (!openWindows.isEmpty()) result.add("车窗未关闭 · " + String.join("、", openWindows));
        return result;
    }

    Long reportedAt() {
        String text = value("time");
        if (text == null) return null;
        try {
            long timestamp = Long.parseLong(text);
            if (timestamp >= 1_000_000_000L && timestamp < 10_000_000_000L) return timestamp * 1000;
            if (timestamp >= 1_000_000_000_000L && timestamp < 10_000_000_000_000L) return timestamp;
        } catch (NumberFormatException ignored) {
            // Only the numeric vehicle timestamp is used to verify a command.
        }
        return null;
    }

    boolean reportedAfter(long requestStarted, Long previousReport) {
        Long timestamp = reportedAt();
        if (timestamp == null || timestamp > receivedAt + 5_000) return false;
        if (previousReport == null) return timestamp >= requestStarted;
        return timestamp > previousReport && timestamp >= requestStarted / 1000 * 1000;
    }

    Target target(VehicleApi.Action action) {
        return switch (action) {
            case LOCK -> locked();
            case UNLOCK -> compareCode("leftFrontDoorLock", 1, 2);
            case POWER_OFF_LOCK -> both(value("okLight") == null
                    ? compareCode("powerGear", 1, 3) : compareCode("okLight", 0, 1), locked());
        };
    }

    private Target locked() {
        Target result = Target.REACHED;
        for (String door : DOORS) {
            result = both(result, compareCode(door, 0, 1));
            result = both(result, compareCode(door + "Lock", 2, 1));
        }
        return result;
    }

    private Target compareCode(String field, int expected, int opposite) {
        Integer actual = integer(value(field));
        if (actual == null) return Target.UNKNOWN;
        if (actual == expected) return Target.REACHED;
        return actual == opposite ? Target.DIFFERENT : Target.UNKNOWN;
    }

    private static Target both(Target first, Target second) {
        if (first == Target.DIFFERENT || second == Target.DIFFERENT) return Target.DIFFERENT;
        return first == Target.REACHED && second == Target.REACHED ? Target.REACHED : Target.UNKNOWN;
    }

    Double number(String name) {
        String value = value(name);
        if (value == null) return null;
        Matcher match = NUMBER.matcher(value);
        if (!match.find()) return null;
        try {
            return Double.valueOf(match.group());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    String reading(String field, String unit) {
        String value = value(field);
        if (value == null) return "—";
        return NUMBER.matcher(value).matches() ? value + unit : value;
    }

    String chargeTime() {
        Integer hours = durationPart("remainingHours", "小时");
        Integer minutes = durationPart("remainingMinutes", "分钟");
        if (hours == null || hours == 0) return minutes == null ? "—" : minutes + " 分钟";
        return minutes == null ? hours + " 小时" : hours + " 小时 " + minutes + " 分钟";
    }

    private Integer durationPart(String field, String unit) {
        String text = value(field);
        if (text == null) return null;
        if (text.endsWith(unit)) text = text.substring(0, text.length() - unit.length()).trim();
        Integer part = integer(text);
        return part == null || part < 0 ? null : part;
    }

    private static Integer integer(String text) {
        if (text == null) return null;
        try {
            return new BigDecimal(text).intValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            return null;
        }
    }

    String recentConsumption() {
        String electric = reading("recentlyFiftyAverageEle", " kWh/100 km");
        String fuel = reading("recentlyFiftyAverageFuel", " L/100 km");
        if (electric.equals("—")) return fuel;
        if (fuel.equals("—")) return electric;
        return electric + "\n" + fuel;
    }
}
