package com.qcby.vehiclecontrol;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

final class VehicleApi {
    static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final ExecutorService CONFIRMATION = Executors.newFixedThreadPool(2);
    static final AtomicLong manualRequests = new AtomicLong();
    static final AtomicBoolean manualInProgress = new AtomicBoolean();
    private static final int MAX_RESPONSE = 256 * 1024;
    private static final int CONFIRM_WINDOW_MILLIS = 13_000;
    private static final int STATUS_CHECK_TIMEOUT_MILLIS = 2_300;
    private static final int POLL_INTERVAL_MILLIS = 1_100;

    enum Action {
        UNLOCK("jscm", "解锁车门", "主驾车门已解锁", "主驾车门仍锁止"),
        LOCK("sdcm", "锁车", "四个车门均已关闭并锁止", "四个车门尚未全部关闭并锁止"),
        POWER_OFF_LOCK("ktgb", "熄火锁车", "车辆已退出 READY，四个车门均已关闭并锁止", "车辆尚未同时确认熄火和锁车");

        final String id;
        final String label;
        final String confirmedState;
        final String differentState;

        Action(String id, String label, String confirmedState, String differentState) {
            this.id = id;
            this.label = label;
            this.confirmedState = confirmedState;
            this.differentState = differentState;
        }
    }

    record ControlResult(boolean confirmed, String message, VehicleStatus status) {}

    private enum Receipt { SUCCESS, SKIPPED, UNKNOWN, UNAVAILABLE }

    @FunctionalInterface
    interface ControlGuard {
        boolean allowed() throws IOException;
    }

    record Endpoint(String scheme, String authority, String password) {
        static Endpoint parse(String scheme, String authority, String password) throws IOException {
            if (scheme.equals("account") && !authority.isEmpty() && !password.isEmpty()) {
                return new Endpoint(scheme, authority, password);
            }
            if (authority.isEmpty() || password.isEmpty()) {
                throw new IOException("请先保存 API 地址和控车密码。");
            }
            try {
                URI uri = new URI(scheme + "://" + authority);
                if ((!scheme.equals("http") && !scheme.equals("https")) || uri.getHost() == null
                        || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                        || uri.getRawFragment() != null || !uri.getPath().isEmpty()
                        || uri.getPort() == 0 || uri.getPort() > 65535 || authority.endsWith(":")) {
                    throw new URISyntaxException("", "Invalid host");
                }
            } catch (URISyntaxException e) {
                throw new IOException("API 地址请输入域名或 IP，可带端口，协议请在上方选择。");
            }
            return new Endpoint(scheme, authority, password);
        }

        URL url(String command) throws IOException {
            return new URL(scheme + "://" + authority + "/byd?id=" + command
                    + "&sign=" + URLEncoder.encode(password, "UTF-8"));
        }

        @Override public String toString() {
            return scheme + "://" + authority;
        }
    }

    static VehicleStatus status(Endpoint endpoint) throws IOException {
        return parseStatus(request(endpoint, "ssck"));
    }

    private static VehicleStatus parseStatus(String body) throws IOException {
        JSONObject json = object(body);
        if (json == null) throw new IOException("车况接口没有返回可解析的 JSON。");
        checkResult(json);
        VehicleStatus status = VehicleStatus.from(json);
        if (!status.hasData()) throw new IOException("车况接口没有返回可识别的车辆数据。");
        return status;
    }

    static void control(Endpoint endpoint, Action action, VehicleStatus before, ControlGuard guard,
                        Consumer<String> checking, Consumer<ControlResult> done) throws IOException {
        if (!guard.allowed()) throw new IOException("设置或操作已变更，指令未发送。");
        long requestStarted = System.currentTimeMillis();
        Receipt receipt;
        try {
            receipt = command(endpoint, action);
        } catch (ApiResponseException e) {
            if (e.definitiveRejection()) throw e;
            receipt = Receipt.UNAVAILABLE;
        } catch (CommandRejectedException e) {
            throw e;
        } catch (IOException e) {
            receipt = Receipt.UNAVAILABLE;
        }
        if (action == Action.POWER_OFF_LOCK) {
            if (receipt != Receipt.SUCCESS) {
                done.accept(new ControlResult(false, "熄火结果未确认，锁车未执行，请核对车辆", null));
                return;
            }
            checking.accept("熄火指令已执行，正在锁车");
            if (!guard.allowed()) {
                done.accept(new ControlResult(false, "熄火指令已执行，设置或操作已变更，锁车未执行", null));
                return;
            }
            try {
                receipt = command(endpoint, Action.LOCK);
            } catch (IOException error) {
                done.accept(new ControlResult(false, "熄火指令已执行，锁车结果未确认，请核对车辆", null));
                return;
            }
        }
        Receipt reply = receipt;
        checking.accept(progress(action, reply));
        CONFIRMATION.execute(() -> {
            ControlResult result;
            try {
                result = confirm(endpoint, action, before, guard, requestStarted, reply);
            } catch (IOException e) {
                result = new ControlResult(false, "结果未确认，核对条件已变更", null);
            }
            done.accept(result);
        });
    }

    private static String progress(Action action, Receipt receipt) {
        return switch (receipt) {
            case SUCCESS -> (action == Action.POWER_OFF_LOCK ? "比亚迪服务报告熄火和锁车操作成功" : "比亚迪服务报告操作成功")
                    + "，正在核对车辆状态";
            case SKIPPED -> "比亚迪服务已跳过执行，正在核对车辆状态";
            case UNAVAILABLE -> "指令回包异常，正在核对车辆状态";
            case UNKNOWN -> "正在核对车辆状态";
        };
    }

    private static ControlResult confirm(Endpoint endpoint, Action action, VehicleStatus before,
                                         ControlGuard guard, long requestStarted, Receipt receipt)
            throws IOException {
        int window = CONFIRM_WINDOW_MILLIS;
        int pollInterval = POLL_INTERVAL_MILLIS;

        Long previousReport = before == null ? null : before.reportedAt();
        VehicleStatus fresh = null;
        boolean readAny = false;
        boolean hasReportTime = false;
        long deadline = System.nanoTime() + window * 1_000_000L;
        while (true) {
            if (!guard.allowed()) return new ControlResult(false, "核对已取消，设置或操作已变更", null);
            long remaining = (deadline - System.nanoTime()) / 1_000_000;
            if (remaining <= pollInterval + 500) break;
            try {
                Thread.sleep(pollInterval);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new ControlResult(false, "车况核对已中断", fresh);
            }
            if (!guard.allowed()) return new ControlResult(false, "核对已取消，设置或操作已变更", null);
            remaining = (deadline - System.nanoTime()) / 1_000_000;
            if (remaining <= 500) break;
            int timeout = Math.min(STATUS_CHECK_TIMEOUT_MILLIS, (int) (remaining / 2));
            try {
                VehicleStatus sample = parseStatus(request(endpoint, "ssck", timeout, timeout));
                readAny = true;
                if (sample.reportedAt() != null) hasReportTime = true;
                if (!sample.reportedAfter(requestStarted, previousReport)) continue;
                if (fresh == null || sample.reportedAt() >= fresh.reportedAt()) fresh = sample;
                if (fresh.target(action) == VehicleStatus.Target.REACHED) {
                    String prefix = receipt == Receipt.SKIPPED ? "比亚迪服务已跳过执行；" : "";
                    return new ControlResult(true, prefix + "车况已确认，" + action.confirmedState, fresh);
                }
            } catch (IOException ignored) {
                // A missed poll does not justify repeating the vehicle command.
            }
        }

        String reason;
        if (fresh != null) {
            reason = fresh.target(action) == VehicleStatus.Target.DIFFERENT
                    ? action.differentState : "新车况缺少可用的门锁或 READY 状态";
        } else if (readAny) {
            reason = hasReportTime ? "车辆尚未上报操作后的新车况" : "接口未提供有效的车辆上报时间";
        } else {
            reason = "暂时无法读取车况";
        }
        String prefix = switch (receipt) {
            case SUCCESS -> action == Action.POWER_OFF_LOCK
                    ? "比亚迪服务报告操作成功，熄火锁车状态未确认 · " : "比亚迪服务报告成功，车况未确认 · ";
            case SKIPPED -> "比亚迪服务已跳过执行，车况未确认 · ";
            case UNAVAILABLE -> "指令回包异常，结果未确认 · ";
            case UNKNOWN -> "结果未确认 · ";
        };
        return new ControlResult(false, prefix + reason, fresh);
    }

    private static Receipt command(Endpoint endpoint, Action action) throws IOException {
        String response = request(endpoint, action.id).trim();
        if (declined(response)) throw new CommandRejectedException(rejectionMessage(response));
        JSONObject json = object(response);
        if (json != null) {
            checkResult(json);
        }
        if (response.contains("跳过执行")) return Receipt.SKIPPED;
        if (acknowledged(response) || (json != null && (json.optBoolean("success", false)
                || json.optBoolean("ok", false) || (json.has("code") && json.optInt("code", -1) == 0)
                || acknowledged(json.optString("message")) || acknowledged(json.optString("msg"))))) {
            return Receipt.SUCCESS;
        }
        return Receipt.UNKNOWN;
    }

    private static String request(Endpoint endpoint, String command) throws IOException {
        return request(endpoint, command, 5_000, 7_000);
    }

    private static String request(Endpoint endpoint, String command, int connectTimeout,
                                  int readTimeout) throws IOException {
        if (endpoint.scheme().equals("account")) {
            return command.equals("ssck") ? LocalAccount.status(endpoint.password())
                    : LocalAccount.command(endpoint.password(), command);
        }
        HttpURLConnection connection;
        try {
            connection = (HttpURLConnection) endpoint.url(command).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(connectTimeout);
            connection.setReadTimeout(readTimeout);
            connection.setUseCaches(false);
            connection.setRequestProperty("Cache-Control", "no-cache");
            connection.setRequestProperty("Connection", "close");
        } catch (IOException e) {
            throw new IOException("无法建立 API 连接。");
        }
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new ApiResponseException(status);
            try (InputStream stream = connection.getInputStream()) {
                if (stream == null) return "";
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    if (bytes.size() + count > MAX_RESPONSE) throw new ApiResponseException("API 响应过大。");
                    bytes.write(buffer, 0, count);
                }
                return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (ApiResponseException e) {
            throw e;
        } catch (IOException e) {
            throw new IOException("API 连接失败或超时，请检查地址、协议和网络。");
        } finally {
            connection.disconnect();
        }
    }

    private static JSONObject object(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end < start) return null;
        try {
            return new JSONObject(text.substring(start, end + 1));
        } catch (JSONException e) {
            return null;
        }
    }

    private static void checkResult(JSONObject json) throws IOException {
        int code = json.optInt("code", 0);
        if (!json.optBoolean("success", true) || !json.optBoolean("ok", true)
                || code < 0 || code >= 400 || declined(json.optString("message"))
                || declined(json.optString("msg"))) {
            throw new CommandRejectedException("车控接口拒绝了请求，请检查控车密码和服务端配置。");
        }
    }

    private static boolean declined(String text) {
        return text.startsWith("失败") || text.startsWith("错误") || text.startsWith("拒绝")
                || text.contains("密码错误") || text.contains("执行失败") || text.contains("请求失败")
                || text.contains("操作失败") || text.contains("获取失败") || text.contains("获取数据失败")
                || loginExpired(text)
                || text.equalsIgnoreCase("false") || text.equalsIgnoreCase("error");
    }

    private static boolean loginExpired(String text) {
        return text.contains("登陆失效") || text.contains("登录失效") || text.contains("未登录");
    }

    private static String rejectionMessage(String text) {
        if (loginExpired(text)) return "比亚迪服务比亚迪账号登录已失效。";
        if (text.contains("密码错误")) return "比亚迪服务报告控车密码错误。";
        if (text.contains("获取失败") || text.contains("获取数据失败")) return "比亚迪服务报告车辆数据获取失败。";
        return "比亚迪服务报告操作失败。";
    }

    private static boolean acknowledged(String text) {
        return text.contains("操作成功") || text.contains("执行成功") || text.equals("成功")
                || text.equalsIgnoreCase("ok") || text.equalsIgnoreCase("success");
    }

    private static final class ApiResponseException extends IOException {
        private final int status;

        ApiResponseException(int status) {
            super("API 返回 HTTP " + status + "。");
            this.status = status;
        }

        ApiResponseException(String message) {
            super(message);
            status = 0;
        }

        boolean definitiveRejection() {
            return status >= 400 && status < 500 && status != 408;
        }
    }

    private static final class CommandRejectedException extends IOException {
        CommandRejectedException(String message) {
            super(message);
        }
    }
}
