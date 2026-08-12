package com.mps;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class DownloadMessage {

    private String type;
    private String percent;
    private String speed;
    private String error;
    private String path;
    private String title;
    private String thumbnail;
    private String current;
    private String total;
    private String downloadId;

    private Integer successCount;
    private Integer failureCount;
    private List<String> successfulFiles;

    private String version;
    private String releaseNotes;
    private String downloadUrl;

    public static class ActiveDownloadState {

        public String id;
        public String url;
        public boolean isVideo;
        public String qualityText;
        public String title;
        public String thumbnail;
        public boolean isPaused;
        public String formatId;
        public String destinationPath;
        public boolean isNetfree;
        public String playlistTitle;
        public String currentState;
        public String lastPercent;
        public String lastSpeed;

    }

    private List<ActiveDownloadState> activeDownloads;
    private Boolean isSingleDownloadActive;

    public DownloadMessage(String type) {
        this.type = type;
    }

    public DownloadMessage(String type, String error) {
        this.type = type;
        this.error = error;
    }

    public static DownloadMessage starting() {
        return new DownloadMessage("starting");
    }

    public static DownloadMessage progress(String percent, String speed) {
        DownloadMessage msg = new DownloadMessage("progress");
        msg.setPercent(percent);
        msg.setSpeed(speed);
        return msg;
    }

    public static DownloadMessage playlistProgress(String current, String total) {
        DownloadMessage msg = new DownloadMessage("playlist_progress");
        msg.setCurrent(current);
        msg.setTotal(total);
        return msg;
    }

    public static DownloadMessage success(String path) {
        DownloadMessage msg = new DownloadMessage("success");
        msg.setPath(path);
        return msg;
    }

    public static DownloadMessage error(String errorMessage) {
        return new DownloadMessage("error", errorMessage);
    }

    public static DownloadMessage updateCheck() {
        return new DownloadMessage("update_check");
    }

    public static DownloadMessage updating() {
        return new DownloadMessage("updating");
    }

    public static DownloadMessage processing() {
        return new DownloadMessage("processing");
    }

    public static DownloadMessage merging() {
        return new DownloadMessage("merging");
    }

    public static DownloadMessage cancelled() {
        return new DownloadMessage("cancelled");
    }

    public static DownloadMessage destinationSelected(String path) {
        DownloadMessage msg = new DownloadMessage("destination_selected");
        msg.setPath(path);
        return msg;
    }

    public static DownloadMessage queueComplete(int successCount, int failureCount, List<String> successfulFiles, String path) {
        DownloadMessage msg = new DownloadMessage("queue_complete");
        msg.setSuccessCount(successCount);
        msg.setFailureCount(failureCount);
        msg.setSuccessfulFiles(successfulFiles);
        msg.setPath(path);
        return msg;
    }

    public static DownloadMessage updateAvailable(String version, String releaseNotes, String downloadUrl) {
        DownloadMessage msg = new DownloadMessage("update_available");
        msg.setVersion(version);
        msg.setReleaseNotes(releaseNotes);
        msg.setDownloadUrl(downloadUrl);
        return msg;
    }

    public static DownloadMessage metadata(String title, String thumbnail) {
        DownloadMessage msg = new DownloadMessage("metadata");
        msg.setTitle(title);
        msg.setThumbnail(thumbnail);
        return msg;
    }

    public static DownloadMessage netfreeBlocked() {
        return new DownloadMessage("netfree_error");
    }

    public static DownloadMessage subsStatus(String error) {
        DownloadMessage msg = new DownloadMessage("subs_status");
        msg.setError(error);
        return msg;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getPercent() {
        return percent;
    }

    public void setPercent(String percent) {
        this.percent = percent;
    }

    public String getSpeed() {
        return speed;
    }

    public void setSpeed(String speed) {
        this.speed = speed;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public String getCurrent() {
        return current;
    }

    public void setCurrent(String current) {
        this.current = current;
    }

    public String getTotal() {
        return total;
    }

    public void setTotal(String total) {
        this.total = total;
    }

    public Integer getSuccessCount() {
        return successCount;
    }

    public void setSuccessCount(Integer successCount) {
        this.successCount = successCount;
    }

    public Integer getFailureCount() {
        return failureCount;
    }

    public void setFailureCount(Integer failureCount) {
        this.failureCount = failureCount;
    }

    public List<String> getSuccessfulFiles() {
        return successfulFiles;
    }

    public void setSuccessfulFiles(List<String> successfulFiles) {
        this.successfulFiles = successfulFiles;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public String getReleaseNotes() {
        return releaseNotes;
    }

    public void setReleaseNotes(String releaseNotes) {
        this.releaseNotes = releaseNotes;
    }

    public String getDownloadUrl() {
        return downloadUrl;
    }

    public void setDownloadUrl(String downloadUrl) {
        this.downloadUrl = downloadUrl;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getThumbnail() {
        return thumbnail;
    }

    public void setThumbnail(String thumbnail) {
        this.thumbnail = thumbnail;
    }

    public String getDownloadId() {
        return downloadId;
    }

    public void setDownloadId(String downloadId) {
        this.downloadId = downloadId;
    }

    public static DownloadMessage restoreState(List<ActiveDownloadState> activeDownloads, boolean isSingleDownloadActive) {
        DownloadMessage msg = new DownloadMessage("restore_state");
        msg.setActiveDownloads(activeDownloads);
        msg.setIsSingleDownloadActive(isSingleDownloadActive);
        return msg;
    }

    public List<ActiveDownloadState> getActiveDownloads() {
        return activeDownloads;
    }

    public void setActiveDownloads(List<ActiveDownloadState> activeDownloads) {
        this.activeDownloads = activeDownloads;
    }

    public Boolean getIsSingleDownloadActive() {
        return isSingleDownloadActive;
    }

    public void setIsSingleDownloadActive(Boolean isSingleDownloadActive) {
        this.isSingleDownloadActive = isSingleDownloadActive;
    }

}
