// types/simulation.ts
export type DriverConditionState = 'ENERGETIC' | 'NORMAL' | 'TIRED' | 'EXHAUSTED' | 'RESTING';

export interface DriverBehaviorEvent {
    runId: string;
    assignmentId: number;
    vehicleId: number;
    driverId: number;
    driverName: string | null;
    sequence: number;
    eventType: 'TASK_STARTED' | 'CONDITION_CHANGED' | 'REST_STARTED' | 'REST_ENDED'
        | 'ARRIVAL_RECOVERED' | 'DRIVER_CHANGED' | 'TASK_ENDED';
    previousCondition: DriverConditionState | null;
    currentCondition: DriverConditionState;
    legIndex: number;
    legProgress: number;
    legExecutedDistanceMeters: number;
    totalDrivingSeconds: number;
    simulationTime: string;
    restDurationSeconds: number | null;
    endReason: 'COMPLETED' | 'FAILED' | 'CANCELLED' | null;
}

export interface DriverBehaviorQuery {
    runId: string;
    assignments: Array<{ assignmentId: number; afterSequence: number }>;
}

export interface DriverBehaviorBatch {
    runId: string;
    assignments: Array<{
        runId: string;
        assignmentId: number;
        completed: boolean;
        latestSequence: number;
        events: DriverBehaviorEvent[];
    }>;
}
export interface POIPairDTO {
    pairId: string;
    startPOIId: number;
    startPOIName: string;
    startLng: number;
    startLat: number;
    startPOIType: string;

    endPOIId: number;
    endPOIName: string;
    endLng: number;
    endLat: number;
    endPOIType: string;

    goodsName: string;
    quantity: number;
    shipmentRefNo: string;

    // 扩展的运输任务信息
    assignmentId?: number;
    assignmentStatus?: string;
    assignmentCurrentActionIndex?: number;
    assignmentCreatedTime?: string;
    assignmentStartTime?: string;
    assignmentEndTime?: string;

    shipmentId?: number;
    shipmentTotalWeight?: number;
    shipmentTotalVolume?: number;
    shipmentStatus?: string;

    vehicleId?: number;
    vehicleLicensePlate?: string;
    vehicleBrand?: string;
    vehicleModelType?: string;
    vehicleCurrentLoad?: number;
    vehicleMaxLoadCapacity?: number;
    vehicleStatus?: string;
    vehicleLongitude?: number;
    vehicleLatitude?: number;

    shipmentItemId?: number;
    shipmentItemName?: string;
    shipmentItemQuantity?: number;
    shipmentItemSku?: string;
    shipmentItemTotalWeight?: number;
    shipmentItemTotalVolume?: number;
}

export interface VehicleInfo {
    id: number;
    licensePlate: string;
    brand?: string;
    modelType?: string;
    currentStatus: string;
    currentLoad: number;
    maxLoadCapacity: number;
    currentLongitude?: number;
    currentLatitude?: number;

    // 司机信息
    driverId?: number;
    driverName?: string;
    driverStatus?: string;
    driverCondition?: {
        state: DriverConditionState;
        restUntil?: string | null;
        remainingSeconds?: number;
        durationSeconds?: number;
    };
    driverPreferenceText?: string;

    // 当前任务信息
    currentAssignment?: {
        id: number;
        status: string;
        route?: {
            startPOIName: string;
            endPOIName: string;
        };
        shipment?: {
            refNo: string;
            goodsName: string;
        };
    };
}
