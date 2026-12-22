package io.github.dudco.paymentplayground.payment.domain

import io.github.dudco.paymentplayground.support.ConflictException
import io.github.dudco.paymentplayground.support.NotFoundException
import io.github.dudco.paymentplayground.support.ProcessingException
import io.github.dudco.paymentplayground.support.UnprocessableException

fun paymentNotFound() = NotFoundException("PAYMENT_NOT_FOUND", "결제를 찾을 수 없습니다.")

fun paymentOrderMismatch() =
	ConflictException("IDEMPOTENCY_KEY_MISMATCH", "주문과 결제 요청이 일치하지 않습니다.")

fun paymentAmountMismatch() =
	UnprocessableException("PAYMENT_AMOUNT_MISMATCH", "요청 금액이 주문 총액과 일치하지 않습니다.")

fun paymentStateConflict() =
	ConflictException("PAYMENT_STATE_CONFLICT", "주문과 승인 기록이 일치하지 않습니다.")

fun paymentProcessingError() =
	ProcessingException("PAYMENT_PROCESSING_ERROR", "결제 처리 결과를 확인할 수 없습니다.")
