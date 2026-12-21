package org.example.duobaan.model.dto;

/**
 * 对话附件（由前端随消息一并提交）：
 * <ul>
 *   <li>IMAGE：content 为 dataURL（data:image/png;base64,...），由支持视觉的文本模型接收；</li>
 *   <li>FILE：content 为文本文件（txt/md/csv/json…）的正文内容；</li>
 *   <li>AUDIO：content 为语音经 ASR 转写后的文本。</li>
 * </ul>
 * 服务端只保存附件元数据（kind/name/mime），不把 base64 与全文写进对话历史，避免行膨胀。
 */
public record ChatAttachment(
        String kind,
        String name,
        String mime,
        String content) {
}
