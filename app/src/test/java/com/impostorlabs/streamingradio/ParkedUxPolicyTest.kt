package com.impostorlabs.streamingradio

import android.app.Activity
import android.app.Application
import android.car.Car
import android.car.drivingstate.CarUxRestrictions
import android.car.drivingstate.CarUxRestrictionsManager
import android.os.Handler
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Answers
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class ParkedUxPolicyTest {
    private var closed = 0
    private val policy = ParkedUxPolicy { closed++ }

    private lateinit var car: Car
    private lateinit var manager: CarUxRestrictionsManager
    private lateinit var carApi: MockedStatic<Car>
    private lateinit var connection: Car.CarServiceLifecycleListener
    private lateinit var unrestricted: CarUxRestrictions
    private lateinit var restricted: CarUxRestrictions
    private var snapshot: CarUxRestrictions? = null
    private var readFailure: Exception? = null
    private var carCreations = 0
    private val listeners =
        mutableListOf<CarUxRestrictionsManager.OnUxRestrictionsChangedListener>()
    private val controllers = mutableListOf<ActivityController<Activity>>()
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUpGuard() {
        resetGuard()
        car = Mockito.mock(Car::class.java)
        manager = Mockito.mock(CarUxRestrictionsManager::class.java)
        unrestricted = restrictions(false)
        restricted = restrictions(true)
        Mockito.`when`(car.getCarManager(Car.CAR_UX_RESTRICTION_SERVICE))
            .thenReturn(manager)
        Mockito.`when`(manager.currentCarUxRestrictions).thenAnswer {
            readFailure?.let { throw it }
            snapshot
        }
        Mockito.doAnswer { invocation ->
            listeners += invocation.getArgument<
                CarUxRestrictionsManager.OnUxRestrictionsChangedListener
            >(0)
            null
        }.`when`(manager).registerListener(
            Mockito.any(CarUxRestrictionsManager.OnUxRestrictionsChangedListener::class.java)
        )
        carApi = Mockito.mockStatic(Car::class.java) { invocation ->
            if (invocation.method.name == "createCar" && invocation.arguments.size == 4) {
                carCreations++
                connection = invocation.getArgument(3)
                car
            } else {
                Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
        AutomotiveUxGuard.initialize(app)
    }

    @After
    fun tearDownGuard() {
        try {
            controllers.asReversed().forEach { controller ->
                if (!controller.get().isDestroyed) {
                    controller.pause().stop().destroy()
                }
            }
        } finally {
            resetGuard()
            if (this::carApi.isInitialized) carApi.close()
        }
    }

    @Test fun startupAndSubscriptionWithoutSnapshotStayRestricted() {
        assertFalse(policy.canUseSettings)
        policy.beginSession()
        assertFalse(policy.canUseSettings)
        assertEquals(1, closed)
    }

    @Test fun onlyExplicitUnrestrictedSnapshotAllowsParkedScreens() {
        val session = policy.beginSession()
        policy.update(session, null)
        assertFalse(policy.canUseSettings)
        policy.update(session, true)
        assertFalse(policy.canUseSettings)
        policy.update(session, false)
        assertTrue(policy.canUseSettings)
    }

    @Test fun drivingRestrictionsCloseAlreadyOpenParkedScreens() {
        val session = policy.beginSession()
        policy.update(session, false)
        val beforeDriving = closed
        policy.update(session, true)
        assertFalse(policy.canUseSettings)
        assertEquals(beforeDriving + 1, closed)
    }

    @Test fun missingResumeSnapshotRevokesPreviouslySafeState() {
        val session = policy.beginSession()
        policy.update(session, false)
        val beforeRefresh = closed
        policy.update(session, null)
        assertFalse(policy.canUseSettings)
        assertEquals(beforeRefresh + 1, closed)
    }

    @Test fun disconnectOrReadFailureBlocksAndRejectsQueuedSafeCallback() {
        val oldSession = policy.beginSession()
        policy.update(oldSession, false)
        policy.invalidate()
        val afterFailure = closed
        policy.update(oldSession, false)
        assertFalse(policy.canUseSettings)
        assertEquals(afterFailure, closed)
    }

    @Test fun reconnectRequiresFreshSnapshotAndRejectsOldCallbacksInBothDirections() {
        val oldSession = policy.beginSession()
        policy.update(oldSession, false)
        val freshSession = policy.beginSession()
        policy.update(oldSession, false)
        assertFalse(policy.canUseSettings)
        policy.update(freshSession, false)
        assertTrue(policy.canUseSettings)
        policy.update(oldSession, true)
        assertTrue(policy.canUseSettings)
        policy.update(freshSession, true)
        assertFalse(policy.canUseSettings)
    }

    @Test fun guardRegistersLifecycleOnceAndFinishesActivityBeforeCarIsReady() {
        AutomotiveUxGuard.initialize(app)
        assertEquals(1, carCreations)
        assertFalse(AutomotiveUxGuard.canUseSettings)

        val activity = openActivity().get()

        assertTrue(trackedActivities().contains(activity))
        assertTrue(activity.isFinishing)
        assertFalse(AutomotiveUxGuard.canUseSettings)
    }

    @Test fun guardAllowsExplicitParkedSnapshotThenFinishesEveryTrackedActivityOnDriving() {
        connectParked()
        val first = openActivity().get()
        val second = openActivity().get()
        assertFalse(first.isFinishing)
        assertFalse(second.isFinishing)
        assertTrue(AutomotiveUxGuard.canUseSettings)

        snapshot = restricted
        listeners.single().onUxRestrictionsChanged(restricted)

        assertFalse(AutomotiveUxGuard.canUseSettings)
        assertTrue(first.isFinishing)
        assertTrue(second.isFinishing)
    }

    @Test fun guardReadsFreshRestrictionsOnResumeInsteadOfTrustingParkedCache() {
        connectParked()
        val controller = openActivity()
        assertFalse(controller.get().isFinishing)
        controller.pause()
        snapshot = restricted

        controller.resume()

        assertFalse(AutomotiveUxGuard.canUseSettings)
        assertTrue(controller.get().isFinishing)
    }

    @Test fun guardTreatsMissingResumeSnapshotAsRestricted() {
        connectParked()
        val controller = openActivity()
        controller.pause()
        snapshot = null

        controller.resume()

        assertFalse(AutomotiveUxGuard.canUseSettings)
        assertTrue(controller.get().isFinishing)
    }

    @Test fun guardTreatsMissingListenerSnapshotAsRestricted() {
        connectParked()
        val activity = openActivity().get()

        listeners.single().onUxRestrictionsChanged(null)

        assertFalse(AutomotiveUxGuard.canUseSettings)
        assertTrue(activity.isFinishing)
    }

    @Test fun guardRemovesDestroyedActivitiesBeforeRestrictionDelivery() {
        connectParked()
        val controller = openActivity()
        val destroyed = controller.get()
        controller.pause().stop().destroy()
        controllers.remove(controller)
        assertFalse(trackedActivities().contains(destroyed))
        val active = openActivity().get()

        snapshot = restricted
        listeners.single().onUxRestrictionsChanged(restricted)

        assertFalse(AutomotiveUxGuard.canUseSettings)
        assertFalse(destroyed.isFinishing)
        assertTrue(active.isFinishing)
    }

    @Test fun guardReadFailureRejectsQueuedSafeDeliveryAndKeepsNewScreensClosed() {
        connectParked()
        val controller = openActivity()
        val staleListener = listeners.single()
        assertTrue(Handler(Looper.getMainLooper()).post {
            staleListener.onUxRestrictionsChanged(unrestricted)
        })
        controller.pause()
        readFailure = IllegalStateException("Synthetic restriction read failure")

        controller.resume()
        assertTrue(controller.get().isFinishing)
        assertFalse(AutomotiveUxGuard.canUseSettings)

        // Execute the actual registered listener after its session was invalidated.
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(AutomotiveUxGuard.canUseSettings)
        assertTrue(controller.get().isFinishing)
        assertTrue(openActivity().get().isFinishing)
    }

    @Test fun guardDisconnectRejectsLateSafeDeliveryUntilFreshConnectionSnapshot() {
        connectParked()
        val activity = openActivity().get()
        val staleListener = listeners.single()
        assertTrue(Handler(Looper.getMainLooper()).post {
            staleListener.onUxRestrictionsChanged(unrestricted)
        })

        connection.onLifecycleChanged(car, false)
        assertFalse(AutomotiveUxGuard.canUseSettings)
        assertTrue(activity.isFinishing)

        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(AutomotiveUxGuard.canUseSettings)
        assertTrue(openActivity().get().isFinishing)

        snapshot = unrestricted
        connection.onLifecycleChanged(car, true)
        assertTrue(AutomotiveUxGuard.canUseSettings)
        assertFalse(openActivity().get().isFinishing)
    }

    @Test fun guardReconnectReplacesListenerAndRejectsOldDeliveriesInBothDirections() {
        connectParked()
        val staleListener = listeners.single()
        val oldActivity = openActivity().get()

        snapshot = null
        connection.onLifecycleChanged(car, true)
        assertTrue(oldActivity.isFinishing)
        assertFalse(AutomotiveUxGuard.canUseSettings)
        assertEquals(2, listeners.size)
        Mockito.verify(manager, Mockito.times(2)).unregisterListener()

        staleListener.onUxRestrictionsChanged(unrestricted)
        assertFalse(AutomotiveUxGuard.canUseSettings)

        snapshot = unrestricted
        listeners.last().onUxRestrictionsChanged(unrestricted)
        val freshActivity = openActivity().get()
        assertTrue(AutomotiveUxGuard.canUseSettings)
        assertFalse(freshActivity.isFinishing)

        staleListener.onUxRestrictionsChanged(restricted)
        assertTrue(AutomotiveUxGuard.canUseSettings)
        assertFalse(freshActivity.isFinishing)

        snapshot = restricted
        listeners.last().onUxRestrictionsChanged(restricted)
        assertFalse(AutomotiveUxGuard.canUseSettings)
        assertTrue(freshActivity.isFinishing)
    }

    private fun connectParked() {
        snapshot = unrestricted
        connection.onLifecycleChanged(car, true)
        assertTrue(AutomotiveUxGuard.canUseSettings)
        assertTrue(listeners.isNotEmpty())
    }

    private fun openActivity(): ActivityController<Activity> {
        val controller = Robolectric.buildActivity(Activity::class.java)
        controllers += controller
        return controller.create().start().resume()
    }

    private fun restrictions(required: Boolean): CarUxRestrictions =
        Mockito.mock(CarUxRestrictions::class.java).also {
            Mockito.`when`(it.isRequiresDistractionOptimization).thenReturn(required)
        }

    @Suppress("UNCHECKED_CAST")
    private fun trackedActivities(): MutableSet<Activity> =
        guardField("activities").get(AutomotiveUxGuard) as MutableSet<Activity>

    private fun guardField(name: String) =
        AutomotiveUxGuard::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun resetGuard() {
        app.unregisterActivityLifecycleCallbacks(AutomotiveUxGuard)
        trackedActivities().clear()
        guardField("manager").set(AutomotiveUxGuard, null)
        guardField("car").set(AutomotiveUxGuard, null)
        guardField("session").setLong(AutomotiveUxGuard, 0L)
        guardField("initialized").setBoolean(AutomotiveUxGuard, false)
        (guardField("policy").get(AutomotiveUxGuard) as ParkedUxPolicy).invalidate()
    }
}
