package com.hoppingmall.common.event

class UnknownEventTypeException(val eventType: String) : IllegalArgumentException("Unknown event type: $eventType")
