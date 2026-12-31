// 按消息和父工具调用归并公开思考增量与终态
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package core

import (
	"strconv"
	"strings"
)

type AgentReasoningPart struct {
	SegmentID       string  `json:"segmentId"`
	ParentToolUseID *string `json:"parentToolUseId"`
	Text            string  `json:"text"`
}

func (b *AgentEventBuilder) Reasoning(messageID string, index int, parent string, text string, isFinal bool) []AgentEvent {
	if !b.IncludeReasoning || messageID == "" {
		return nil
	}
	key := parent + ":" + messageID + ":" + strconv.Itoa(index)
	position, exists := b.positions[key]
	if b.completedParts[key] || (!exists && text == "") {
		return nil
	}
	events := []AgentEvent{}
	appendEvent := func(kind AgentEventType, delta *string) {
		event := b.NewEvent(kind)
		event.SegmentID = key
		event.ParentToolUseID = NonEmptyStringPtr(parent)
		event.Delta = delta
		events = append(events, event)
	}
	if !exists {
		if b.positions == nil {
			b.positions = map[string]int{}
			b.completedParts = map[string]bool{}
		}

		position = len(b.parts)
		b.positions[key] = position
		b.parts = append(b.parts, AgentReasoningPart{
			SegmentID:       key,
			ParentToolUseID: NonEmptyStringPtr(parent),
		})
		appendEvent(AgentEventReasoningStarted, nil)
	}

	part := &b.parts[position]
	if isFinal {
		if strings.HasPrefix(text, part.Text) {
			text = text[len(part.Text):]
		} else {
			text = ""
		}
	}

	if text != "" {
		part.Text += text
		appendEvent(AgentEventReasoningDelta, &text)
	}

	if isFinal {
		b.completedParts[key] = true
		appendEvent(AgentEventReasoningCompleted, nil)
	}
	return events
}
