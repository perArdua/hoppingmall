package com.hoppingmall.common.event

class UnknownEventTypeException(eventType: String) : IllegalArgumentException("Unknown event type: $eventType")
